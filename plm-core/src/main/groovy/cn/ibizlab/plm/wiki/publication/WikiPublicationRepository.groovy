package cn.ibizlab.plm.wiki.publication

import java.sql.Connection
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.Executor
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import javax.sql.DataSource
import net.ibizsys.central.cloud.core.spring.rt.ServiceHub

final class WikiPublicationRepository {
    static final int MAX_ROWS = 512
    static final int MAX_TEXT = 2 * 1024 * 1024
    private final DataSource source
    private final String jdbcUrl
    private final String serverId
    private final String schema
    private final String timeZone
    private static final Executor DIRECT = { Runnable action -> action.run() } as Executor

    WikiPublicationRepository(Object system) {
        def settings = system.getSystemRuntimeSetting()
        String tag = setting(settings, 'primaryDataSourceTag')
        this.jdbcUrl = setting(settings, 'primaryJdbcUrl')
        this.serverId = setting(settings, 'primaryServerUuid')
        this.schema = setting(settings, 'primarySchema')
        this.timeZone = setting(settings, 'databaseTimeZone')
        if (!(schema ==~ /[A-Za-z0-9_]{1,64}/)
                || !(serverId ==~ /[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}/)
                || !(timeZone ==~ /[+-](?:0[0-9]|1[0-3]):[0-5][0-9]|[+-]14:00/)
                || ZoneOffset.of(timeZone) != ZoneId.systemDefault().getRules().getOffset(Instant.now()))
            throw unavailable()
        def nativeScheme = system.getDataEntityRuntime('PAGE').getSysDBSchemeRuntimeMust()
        if (nativeScheme.getDataSourceTag() != tag) throw unavailable()
        DataSource selected = ServiceHub.getInstance().getDataSource(tag, false)
        if (selected == null || selected.getClass().getName() != 'com.zaxxer.hikari.HikariDataSource'
                || selected.getJdbcUrl() != jdbcUrl || selected.getConnectionTimeout() < 250L
                || selected.getConnectionTimeout() > 5000L) throw unavailable()
        this.source = selected
    }

    private static String setting(Object settings, String name) {
        Object value = settings.getParam('wiki.publication.' + name, (String) null)
        if (!(value instanceof String) || value.length() == 0 || value.length() > 2048) throw unavailable()
        return (String) value
    }

    private static SecurityException unavailable() { new SecurityException('Publication datasource unavailable') }

    Map snapshot(String kind, String share) {
        WikiShareCapability.kind(kind)
        WikiShareCapability.nativeId(share)
        return readSnapshot(source.getConnection(), kind, share, jdbcUrl, serverId, schema, timeZone)
    }

    private static Map readSnapshot(Connection connection, String kind, String share,
            String jdbcUrl, String serverId, String schema, String timeZone) {
        boolean autoCommit
        boolean readOnly
        int isolation
        int timeout
        boolean captured = false
        boolean ownedTransaction = false
        boolean changed = false
        Throwable primary = null
        try {
            autoCommit = connection.getAutoCommit()
            readOnly = connection.isReadOnly()
            isolation = connection.getTransactionIsolation()
            timeout = connection.getNetworkTimeout()
            captured = true
            def metadata = connection.getMetaData()
            if (!autoCommit || metadata.getURL() != jdbcUrl || !supportedMySQL(metadata)) throw unavailable()
            changed = true
            connection.setNetworkTimeout(DIRECT, 5000)
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ)
            connection.setReadOnly(true)
            connection.setAutoCommit(false)
            ownedTransaction = true
            if (connection.getAutoCommit() || !connection.isReadOnly()
                    || connection.getTransactionIsolation() != Connection.TRANSACTION_REPEATABLE_READ)
                throw unavailable()
            def identity = connection.prepareStatement(
                    'SELECT @@read_only AS ro, @@super_read_only AS sro, @@server_uuid AS sid,'
                    + ' DATABASE() AS db, @@session.time_zone AS tz,'
                    + ' @@lower_case_table_names AS lctn, VERSION() AS version')
            Integer caseMode
            try {
                identity.setQueryTimeout(3)
                def result = identity.executeQuery()
                try {
                    if (!result.next() || flag(result, 'ro') != 0 || flag(result, 'sro') != 0
                            || result.getString('sid') != serverId || result.getString('db') != schema
                            || result.getString('tz') != timeZone
                            || result.getString('version') != metadata.getDatabaseProductVersion()) throw unavailable()
                    caseMode = flag(result, 'lctn')
                    if (!(caseMode in [0, 1]) || result.next()) throw unavailable()
                } finally { result.close() }
            } finally { identity.close() }
            Map<String, String> physical = verifySchema(connection, schema, caseMode)
            return query(connection, kind, share, schema, physical)
        } catch (Throwable error) {
            primary = error
            throw unavailable()
        } finally {
            try {
                if (ownedTransaction) connection.rollback()
                if (captured && changed) {
                    connection.setAutoCommit(autoCommit)
                    connection.setReadOnly(readOnly)
                    connection.setTransactionIsolation(isolation)
                    connection.setNetworkTimeout(DIRECT, timeout)
                }
            } catch (Throwable error) {
                if (primary == null) throw unavailable()
            } finally {
                try { connection.close() }
                catch (Throwable ignored) { if (primary == null) throw unavailable() }
            }
        }
    }

    // The retained 5.7.26/5.7.41 family includes super_read_only; no older/fork fallback.
    private static boolean supportedMySQL(java.sql.DatabaseMetaData metadata) {
        if (metadata.getDatabaseProductName() != 'MySQL') return false
        String version = metadata.getDatabaseProductVersion()
        def parts = version =~ /^(5\.7|8\.0)\.([1-9][0-9]{0,2})(?:-log)?$/
        if (!parts.matches()) return false
        int major = parts.group(1).startsWith('5') ? 5 : 8
        int minor = major == 5 ? 7 : 0
        int patch = Integer.parseInt(parts.group(2))
        return metadata.getDatabaseMajorVersion() == major && metadata.getDatabaseMinorVersion() == minor
                && patch >= (major == 5 ? 26 : 11)
    }

    private static Map<String, String> verifySchema(Connection connection, String schema, int caseMode) {
        def tables = connection.prepareStatement('SELECT TABLE_SCHEMA,TABLE_NAME,TABLE_TYPE,ENGINE'
                + ' FROM information_schema.TABLES'
                + " WHERE BINARY TABLE_SCHEMA=? AND LOWER(TABLE_NAME) IN ('page','space')")
        Map<String, String> physical = [:]
        try {
            tables.setQueryTimeout(3)
            tables.setString(1, schema)
            def result = tables.executeQuery()
            try {
                while (result.next()) {
                    String name = result.getString('TABLE_NAME')
                    if (!(name ==~ /[A-Za-z_][A-Za-z0-9_]{0,63}/)) throw unavailable()
                    String nativeName = name.toUpperCase(Locale.ROOT)
                    if (result.getString('TABLE_SCHEMA') != schema || result.getString('TABLE_TYPE') != 'BASE TABLE'
                            || result.getString('ENGINE') != 'InnoDB' || !['PAGE', 'SPACE'].contains(nativeName)
                            || physical.containsKey(nativeName)
                            || name != (caseMode == 0 ? nativeName : nativeName.toLowerCase(Locale.ROOT)))
                        throw unavailable()
                    physical[nativeName] = name
                }
                if (physical.keySet() != (['PAGE', 'SPACE'] as Set)) throw unavailable()
            } finally { result.close() }
        } finally { tables.close() }
        def columns = connection.prepareStatement('SELECT TABLE_SCHEMA,TABLE_NAME,COLUMN_NAME,DATA_TYPE,'
                + 'CHARACTER_MAXIMUM_LENGTH,IS_NULLABLE,COLUMN_DEFAULT,EXTRA,GENERATION_EXPRESSION'
                + ' FROM information_schema.COLUMNS'
                + " WHERE BINARY TABLE_SCHEMA=? AND ((BINARY TABLE_NAME=?"
                + " AND UPPER(COLUMN_NAME) IN ('SHARE_REVISION','PUBLISH_FORMAT_TYPE'))"
                + " OR (BINARY TABLE_NAME=? AND UPPER(COLUMN_NAME)='SHARE_REVISION'))")
        try {
            columns.setQueryTimeout(3)
            columns.setString(1, schema)
            columns.setString(2, physical.PAGE)
            columns.setString(3, physical.SPACE)
            def result = columns.executeQuery()
            try {
                Set names = new HashSet<>()
                while (result.next()) {
                    String column = result.getString('COLUMN_NAME')
                    String table = result.getString('TABLE_NAME')
                    if (!(column ==~ /[A-Za-z_][A-Za-z0-9_]{0,63}/)) throw unavailable()
                    String name = column.toUpperCase(Locale.ROOT)
                    String nativeName = physical.find { key, value -> value == table }?.key
                    if (result.getString('TABLE_SCHEMA') != schema || nativeName == null
                            || result.getString('DATA_TYPE') != 'varchar' || result.getString('IS_NULLABLE') != 'YES'
                            || result.getLong('CHARACTER_MAXIMUM_LENGTH') != (name == 'SHARE_REVISION' ? 32L : 60L)
                            || result.getString('COLUMN_DEFAULT') != null || result.getString('EXTRA') != ''
                            || result.getString('GENERATION_EXPRESSION') != ''
                            || !names.add(nativeName + '.' + name)) throw unavailable()
                }
                if (names != (['PAGE.SHARE_REVISION', 'SPACE.SHARE_REVISION', 'PAGE.PUBLISH_FORMAT_TYPE'] as Set))
                    throw unavailable()
            } finally { result.close() }
        } finally { columns.close() }
        return Collections.unmodifiableMap(physical)
    }

    private static String qualified(String schema, String table) {
        if (!(schema ==~ /[A-Za-z0-9_]{1,64}/) || !(table ==~ /[A-Za-z_][A-Za-z0-9_]{0,63}/))
            throw unavailable()
        return '`' + schema + '`.`' + table + '`'
    }

    private static String boundedText(java.sql.ResultSet result, String key, int remaining) {
        Reader reader = result.getCharacterStream(key)
        if (reader == null) return null
        try {
            StringBuilder text = new StringBuilder()
            char[] buffer = new char[4096]
            int count
            while ((count = reader.read(buffer)) != -1) {
                if (count > remaining - text.length()) throw unavailable()
                text.append(buffer, 0, count)
            }
            return text.toString()
        } finally { reader.close() }
    }

    private static Integer flag(java.sql.ResultSet result, String key) {
        int value = result.getInt(key)
        return result.wasNull() ? null : value
    }

    private static Map query(Connection connection, String kind, String share, String schema, Map<String, String> physical) {
        String pagesTable = qualified(schema, physical.PAGE), spaceTable = qualified(schema, physical.SPACE)
        String owner = (kind == 'space' ? spaceTable : pagesTable) + ' s'
        String spaceJoin = 'JOIN ' + spaceTable + (kind == 'space' ? ' x ON x.ID=s.ID' : ' x ON x.ID=s.SPACE_ID')
        String shareSpace = kind == 'space' ? 's.ID' : 's.SPACE_ID'
        String subset = kind == 'space' ? 's.SHARED_PAGES' : 'NULL'
        String descendants = kind == 'page' ? 's.IS_SHARED_SUBSET' : 'NULL'
        // Keep leading continuation operators inside one Groovy expression.
        String sql = ('SELECT s.ID AS share_id, ' + shareSpace + ' AS share_space_id,'
                + ' s.SHARE_REVISION AS share_revision, x.SHARE_REVISION AS space_revision, s.IS_SHARED AS share_enabled,'
                + ' s.ACCESS_PASSWORD AS share_password, ' + subset + ' AS share_pages,'
                + descendants + ' AS share_subset,'
                + ' (s.EXPIRATION_DATE IS NULL OR DATE(s.EXPIRATION_DATE)>=CURRENT_DATE) AS unexpired,'
                + ' s.IS_DELETED AS share_deleted, s.IS_ARCHIVED AS share_archived,'
                + ' x.IS_DELETED AS space_deleted, x.IS_ARCHIVED AS space_archived,'
                + ' UNIX_TIMESTAMP() AS server_now,'
                + ' p.ID AS id,p.SPACE_ID AS space_id,p.PARENT_ID AS parent_id,'
                + ' p.IS_PUBLISHED AS is_published,p.IS_DELETED AS is_deleted,p.IS_ARCHIVED AS is_archived,'
                + ' p.PUBLISH_NAME AS publish_name,p.PUBLISH_CONTENT AS publish_content,'
                + ' p.PUBLISH_FORMAT_TYPE AS publish_format_type'
                + ' FROM ' + owner + ' ' + spaceJoin + ' LEFT JOIN ' + pagesTable + ' p ON p.SPACE_ID=x.ID'
                + ' WHERE s.ID=? ORDER BY p.ID LIMIT ?')
        def statement = connection.prepareStatement(sql)
        try {
            statement.setQueryTimeout(3)
            statement.setString(1, share)
            statement.setInt(2, MAX_ROWS + 1)
            def result = statement.executeQuery()
            try {
                Map authority = null
                List<Map> pages = []
                int text = 0
                while (result.next()) {
                    if (pages.size() >= MAX_ROWS) throw unavailable()
                    if (authority == null) {
                        authority = [:]
                        for (String key : ['share_id', 'share_space_id', 'share_revision', 'space_revision', 'share_enabled',
                                'share_password', 'share_pages', 'share_subset'])
                            authority[key] = boundedText(result, key, 65536)
                        for (String key : ['unexpired', 'share_deleted', 'share_archived', 'space_deleted', 'space_archived'])
                            authority[key] = flag(result, key)
                        authority.server_now = result.getLong('server_now')
                    }
                    if (result.getString('id') != null) {
                        Map row = [:]
                        for (String key : ['id', 'space_id', 'parent_id', 'publish_name', 'publish_content', 'publish_format_type']) {
                            row[key] = boundedText(result, key, MAX_TEXT - text)
                            text += row[key]?.length() ?: 0
                        }
                        if (text > MAX_TEXT) throw unavailable()
                        for (String key : ['is_published', 'is_deleted', 'is_archived'])
                            row[key] = flag(result, key)
                        pages.add(Collections.unmodifiableMap(row))
                    }
                }
                if (authority == null) throw new SecurityException('Publication denied')
                return [authority: Collections.unmodifiableMap(authority), pages: Collections.unmodifiableList(pages)]
            } finally { result.close() }
        } finally { statement.close() }
    }

    static Set<String> visible(Map snapshot, String kind) {
        WikiShareCapability.kind(kind)
        Map a = snapshot.authority
        if (!(a.share_revision ==~ /[a-f0-9]{32}/) || a.share_deleted != 0 || a.share_archived != 0
                || a.space_deleted != 0 || a.space_archived != 0 || a.unexpired != 1
                || !(['1', '2'].contains(a.share_enabled))) throw new SecurityException('Publication denied')
        if (kind == 'page' && a.share_enabled != '1') throw new SecurityException('Publication denied')
        Map<String, Map> pages = snapshot.pages.collectEntries { Map row -> [(row.id): row] }
        if (pages.size() != snapshot.pages.size()) throw new SecurityException('Publication denied')
        Set<String> custom = new HashSet<>()
        if (kind == 'space' && a.share_enabled == '2') {
            if (!(a.share_pages instanceof String) || a.share_pages.length() > 65536)
                throw new SecurityException('Publication denied')
            for (String id : a.share_pages.split(',', -1)) {
                if (!custom.add(WikiShareCapability.nativeId(id))) throw new SecurityException('Publication denied')
            }
        }
        Set<String> allowed = new HashSet<>()
        for (Map row : pages.values()) {
            if (row.space_id != a.share_space_id || row.is_published != 1 || row.is_deleted != 0 || row.is_archived != 0)
                continue
            Set<String> seen = new HashSet<>()
            Map cursor = row
            boolean includesRoot = false
            for (int depth = 0; depth < 64 && cursor != null; depth++) {
                if (!seen.add((String) cursor.id) || cursor.space_id != a.share_space_id
                        || cursor.is_published != 1 || cursor.is_deleted != 0 || cursor.is_archived != 0) break
                if (cursor.id == a.share_id) includesRoot = true
                if (cursor.parent_id == null) {
                    if (kind == 'space' ? a.share_enabled == '1' || custom.contains(row.id)
                            : includesRoot && (row.id == a.share_id || a.share_subset == '1'))
                        allowed.add((String) row.id)
                    break
                }
                cursor = pages[cursor.parent_id]
            }
        }
        if (kind == 'page' && !allowed.contains(a.share_id)) throw new SecurityException('Publication denied')
        return Collections.unmodifiableSet(allowed)
    }

    static String capabilityRevision(Map snapshot) {
        Map row = snapshot.authority
        if (!(row.share_revision ==~ /[a-f0-9]{32}/)
                || row.space_revision != null && !(row.space_revision ==~ /[a-f0-9]{32}/))
            throw new SecurityException('Publication denied')
        String input = [row.share_revision, row.share_space_id, row.space_revision ?: 'legacy-space'].join('|')
        return MessageDigest.getInstance('SHA-256').digest(input.getBytes(StandardCharsets.UTF_8))
                .encodeHex().toString().substring(0, 32)
    }
}
