package cn.ibizlab.plm.wiki.publication

import cn.ibizlab.plm.wiki.articlepage.ArticlePage
import com.fasterxml.jackson.databind.ObjectMapper
import groovy.json.JsonSlurper
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.nio.charset.StandardCharsets
import javax.servlet.ReadListener
import javax.servlet.ServletInputStream
import javax.servlet.http.HttpServletRequest
import net.ibizsys.central.ISystemRuntimeSetting
import net.ibizsys.central.SystemRuntimeSetting
import net.ibizsys.central.cloud.core.IServiceSystemRuntime
import net.ibizsys.central.cloud.core.security.IEmployeeContext
import net.ibizsys.central.cloud.core.service.ISysServiceAPIRequestMappingAdapter
import net.ibizsys.central.cloud.core.service.util.ResponseExceptionHandler
import net.ibizsys.central.service.SysServiceAPIRuntimeException
import net.ibizsys.central.cloud.core.sysutil.ISysUAAUtilRuntime
import net.ibizsys.central.util.EntityDTO
import net.ibizsys.central.util.IEntityDTO
import net.ibizsys.central.dataentity.service.IDEMethodDTORuntime
import net.ibizsys.model.dataentity.action.IPSDEAction
import net.ibizsys.model.dataentity.action.IPSDELogicAction
import net.ibizsys.model.dataentity.action.IPSDEActionReturn
import net.ibizsys.model.dataentity.logic.IPSDELogic
import net.ibizsys.model.dataentity.service.IPSDEMethodDTO
import net.ibizsys.runtime.security.IUserContext
import net.ibizsys.runtime.security.UserContext
import org.junit.jupiter.api.Test
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.servlet.mvc.method.RequestMappingInfo
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.springframework.context.i18n.LocaleContextHolder
import org.springframework.web.servlet.i18n.AcceptHeaderLocaleResolver
import net.ibizsys.runtime.util.Errors
import static org.junit.jupiter.api.Assertions.*

// Offline controlled dependencies only. This suite never starts Spring, HTTP or JDBC.
class WikiPublicationBoundaryTest {
    private static Object proxy(Class type, Closure handler) {
        Proxy.newProxyInstance(type.classLoader, [type] as Class[], { Object object, java.lang.reflect.Method method, Object[] args ->
            if (method.name == 'toString') return type.simpleName
            if (method.name == 'hashCode') return System.identityHashCode(object)
            if (method.name == 'equals') return object.is(args[0])
            handler.call(method.name, args)
        } as java.lang.reflect.InvocationHandler)
    }

    private static IPSDEAction metadata() {
        IPSDELogic logic = (IPSDELogic) proxy(IPSDELogic) { name, args ->
            name == 'getCodeName' ? 'publish_page' : null
        }
        IPSDEActionReturn output = (IPSDEActionReturn) proxy(IPSDEActionReturn) { name, args ->
            name == 'getType' ? 'VOID' : null
        }
        return (IPSDELogicAction) proxy(IPSDELogicAction) { name, args ->
            name == 'getPSDELogic' ? logic : name == 'getName' ? 'publish_page'
                : name == 'getActionType' ? 'DELOGIC' : name == 'getBatchActionMode' ? 0
                : name == 'getPSDEActionReturnMust' ? output : null
        }
    }

    private static EntityDTO row(Map values) {
        EntityDTO dto = new EntityDTO()
        values.each { key, value -> dto.set((String) key, value) }
        return dto
    }

    private static SystemRuntimeSetting publicationSettings() {
        return new SystemRuntimeSetting(null, ['wiki.publication.enabled': true,
            'wiki.publication.singleNodeDeployment': true])
    }

    private static EntityDTO dynamicRow(Map values) {
        IPSDEMethodDTO model = (IPSDEMethodDTO) proxy(IPSDEMethodDTO) { name, args ->
            name == 'getType' ? 'DEFAULT' : null
        }
        IDEMethodDTORuntime runtime = (IDEMethodDTORuntime) proxy(IDEMethodDTORuntime) { name, args ->
            name == 'isEnableAny' ? true : name == 'getPSDEMethodDTO' ? model : null
        }
        EntityDTO dto = row([:])
        dto.setDEMethodDTORuntime(runtime)
        values.each { key, value -> dto.set((String) key, value) }
        return dto
    }

    private static HttpServletRequest bodyRequest(String text, long declaredLength = -1L) {
        byte[] raw = text.getBytes(StandardCharsets.UTF_8)
        ByteArrayInputStream input = new ByteArrayInputStream(raw)
        ServletInputStream stream = new ServletInputStream() {
            @Override int read() { input.read() }
            @Override int read(byte[] bytes, int offset, int count) { input.read(bytes, offset, count) }
            @Override boolean isFinished() { input.available() == 0 }
            @Override boolean isReady() { true }
            @Override void setReadListener(ReadListener listener) { throw new UnsupportedOperationException() }
        }
        return (HttpServletRequest) proxy(HttpServletRequest) { name, args ->
            name == 'getMethod' ? 'POST' : name == 'getParameterMap' ? [:]
                : name == 'getContentLengthLong' ? declaredLength : name == 'getContentType' ? 'application/json'
                : name == 'getInputStream' ? stream : null
        }
    }

    static class PageProbe extends ArticlePage {
        IPSDEAction publicationAction = WikiPublicationBoundaryTest.metadata()
        Closure controlledAction
        List<String> order = []

        @Override
        IPSDEAction getPSDEAction(String name) { publicationAction }

        @Override
        protected Object onExecuteActionSingle(String name, IPSDEAction action, Object[] args, Object data) {
            order.add(name)
            return controlledAction.call(name, args[0])
        }

        Object dispatch(String name, IEntityDTO dto, IPSDEAction action = publicationAction) {
            return super.onExecuteAction(name, action, [dto] as Object[], [forgedPublication: true])
        }

        Object dispatchBatch(String name, List<IEntityDTO> rows) {
            return super.onExecuteAction(name, publicationAction, [rows] as Object[], null)
        }
    }

    @Test
    void closedDtoUsesRealJacksonWithoutAnyOrGroovyPropertyEscape() {
        String content = "Unicode \u4e2d\u6587 \ud83d\ude42 e\u0301 '\" \\\nline two"
        Map input = [id: 'page', space_id: 'space', parent_id: 'hidden', publish_name: 'Published',
            publish_content: content, publish_format_type: 'MD', content: 'SECRET',
            access_password: 'SECRET', attachments: [[id: 'private']], arbitrary: 'SECRET']
        String json = new ObjectMapper().writeValueAsString(WikiPublicationMapper.publication(input, ['page'] as Set))
        Map actual = new ObjectMapper().readValue(json, Map)
        assertEquals(['id', 'space_id', 'parent_id', 'publish_name', 'publish_content', 'publish_format_type'] as Set, actual.keySet())
        assertEquals(content, actual.publish_content)
        assertNull(actual.parent_id)
        assertFalse(json.contains('SECRET'))
    }

    @Test
    void actualArticlePageOverrideStripsForgedSnapshotAndPreservesAbsentVersusNull() {
        PageProbe page = new PageProbe()
        page.controlledAction = { name, dto -> dto }
        for (Object value : ['HTML', null]) {
            EntityDTO draft = dynamicRow([id: 'one', format_type: 'HTML', content: 'new draft',
                publish_format_type: value, arbitrary: [private: 'caller']])
            page.dispatch('Update', draft)
            assertFalse(draft.contains('publish_format_type'))
        }
        EntityDTO missing = row([id: 'one', content: 'draft'])
        page.dispatch('Create', missing)
        assertFalse(missing.contains('publish_format_type'))
        EntityDTO recovery = row([id: 'one', publish_content: 'historical body', publish_format_type: 'HTML'])
        page.dispatch('Update', recovery)
        assertTrue(recovery.contains('publish_format_type'))
        assertNull(recovery.get('publish_format_type'))
    }

    @Test
    void actualOverrideCapturesPublicationAndRestoresThreadScopeOnNestedSaveAndFailure() {
        PageProbe page = new PageProbe()
        EntityDTO dto = row([id: 'one', name: 'title', content: 'body', format_type: 'MD'])
        page.controlledAction = { name, current ->
            if (name == 'publish_page') {
                current.set('publish_name', current.get('name'))
                current.set('publish_content', current.get('content'))
                return page.dispatch('Update', current)
            }
            assertEquals('MD', current.get('publish_format_type'))
            return current
        }
        assertSame(dto, page.dispatch('publish_page', dto))
        assertEquals(['publish_page', 'Update'], page.order)
        RuntimeException original = new RuntimeException('controlled downstream failure')
        page.controlledAction = { name, current -> throw original }
        assertSame(original, assertThrows(RuntimeException) { page.dispatch('publish_page', dto) })
        page.controlledAction = { name, current -> current }
        dto.reset('publish_name')
        dto.reset('publish_content')
        page.dispatch('Update', dto)
        assertFalse(dto.contains('publish_format_type'), 'Reused thread cannot retain publication scope')
    }

    @Test
    void fakeMetadataCrossInstanceAndUnrelatedDtoCannotBorrowPublicationScope() {
        PageProbe page = new PageProbe(), other = new PageProbe()
        other.controlledAction = { name, current -> current }
        EntityDTO dto = row([id: 'one', name: 'title', content: 'body', format_type: 'MD'])
        page.controlledAction = { name, current ->
            if (name == 'publish_page') {
                current.set('publish_name', 'title')
                current.set('publish_content', 'body')
                EntityDTO unrelated = row([id: 'two', format_type: 'MD', publish_name: 'title', publish_content: 'body'])
                other.dispatch('Update', current)
                assertNull(current.get('publish_format_type'))
                page.dispatch('Update', unrelated)
                assertNull(unrelated.get('publish_format_type'))
                return page.dispatch('Update', current)
            }
            return current
        }
        page.dispatch('publish_page', dto, metadata())
        assertNull(dto.get('publish_format_type'), 'A different action object is not authoritative metadata')
        page.dispatch('publish_page', dto)
        assertEquals('MD', dto.get('publish_format_type'))
    }

    @Test
    void nestedPublicationRestoresOuterScopeAndDoesNotConfuseCreatedKeys() {
        PageProbe page = new PageProbe()
        EntityDTO outer = row([id: 'outer', name: 'outer', content: 'body', format_type: 'MD'])
        EntityDTO nested = row([id: 'undefined', name: 'inner', content: 'body2', format_type: 'HTML'])
        page.controlledAction = { name, current ->
            if (name == 'publish_page') {
                current.set('publish_name', current.get('name'))
                current.set('publish_content', current.get('content'))
                if (current.is(outer)) page.dispatch('publish_page', nested)
                else current.set('id', 'created-by-native-save')
                return page.dispatch(current.is(outer) ? 'Update' : 'Create', current)
            }
            assertEquals(current.is(outer) ? 'MD' : 'HTML', current.get('publish_format_type'))
            return current
        }
        page.dispatch('publish_page', outer)
        assertEquals('MD', outer.get('publish_format_type'))
        assertEquals('HTML', nested.get('publish_format_type'))
    }

    @Test
    void realOverridePreservesSnapshotAcrossDraftFormatEditAndRejectsRetargeting() {
        PageProbe page = new PageProbe()
        EntityDTO source = row([id: 'one', name: 'title', content: 'published', format_type: 'MD'])
        Map persisted = [:]
        page.controlledAction = { name, current ->
            if (name == 'publish_page') {
                current.set('publish_name', current.get('name'))
                current.set('publish_content', current.get('content'))
                return page.dispatch('Save', current)
            }
            if (name == 'Save') return page.dispatch('Update', current)
            current.any().each { key, value -> persisted[key] = value }
            current
        }
        page.dispatch('publish_page', source)
        assertEquals(['publish_page', 'Save', 'Update'], page.order)
        page.dispatch('Update', row([id: 'one', content: 'unpublished second draft',
            format_type: 'HTML', PUBLISH_FORMAT_TYPE: 'HTML', arbitrary: 'caller']))
        assertEquals('HTML', persisted.format_type)
        assertEquals('MD', persisted.publish_format_type)
        assertEquals('published', persisted.publish_content)
        page.controlledAction = { name, current ->
            if (name == 'publish_page') {
                current.set('id', 'another-page')
                current.set('publish_name', current.get('name'))
                current.set('publish_content', current.get('content'))
                return page.dispatch('Update', current)
            }
            assertNull(current.get('publish_format_type'))
            current
        }
        page.dispatch('publish_page', row([id: 'one', name: 'title', content: 'body', format_type: 'MD']))
    }

    @Test
    void nestedThrowRestoresOuterFrameAndBatchCannotCreatePublicationProof() {
        PageProbe page = new PageProbe()
        EntityDTO outer = row([id: 'outer', name: 'outer', content: 'body', format_type: 'MD'])
        RuntimeException rejection = new RuntimeException('nested failure')
        page.controlledAction = { name, current ->
            if (name == 'publish_page') {
                if (!current.is(outer)) throw rejection
                assertSame(rejection, assertThrows(RuntimeException) {
                    page.dispatch('publish_page', row([id: 'inner', name: 'inner', content: 'body', format_type: 'HTML']))
                })
                current.set('publish_name', current.get('name'))
                current.set('publish_content', current.get('content'))
                return page.dispatch('Update', current)
            }
            assertEquals('MD', current.get('publish_format_type'))
            current
        }
        page.dispatch('publish_page', outer)
        assertEquals('MD', outer.get('publish_format_type'))
        page.controlledAction = { name, current -> current }
        page.dispatch('Update', row([id: 'outer', publish_format_type: null]))
        def field = ArticlePage.getDeclaredField('publicationScope')
        field.accessible = true
        assertNull(((ThreadLocal) field.get(page)).get())
        List<IEntityDTO> batch = [row([id: 'batch', name: 'batch', content: 'body', format_type: 'HTML'])]
        page.controlledAction = { name, current ->
            if (name == 'publish_page') {
                current.set('publish_name', current.get('name'))
                current.set('publish_content', current.get('content'))
                return page.dispatch('Update', current)
            }
            current
        }
        page.dispatchBatch('publish_page', batch)
        assertNull(batch[0].get('publish_format_type'), 'Batch lacks a single publication source frame')
    }

    @Test
    void controlledAccessLockAndDuringSaveFailuresPropagateAndLeaveNoScope() {
        for (String stage : ['access', 'locked', 'write']) {
            PageProbe page = new PageProbe()
            EntityDTO dto = row([id: 'one', name: 'title', content: 'body', format_type: 'MD'])
            RuntimeException rejection = new RuntimeException(stage)
            page.controlledAction = { name, current ->
                if (stage == 'access' || stage == 'locked') throw rejection
                if (name == 'publish_page') {
                    current.set('publish_name', 'title')
                    current.set('publish_content', 'body')
                    return page.dispatch('Update', current)
                }
                throw rejection
            }
            assertSame(rejection, assertThrows(RuntimeException) { page.dispatch('publish_page', dto) })
            def field = ArticlePage.getDeclaredField('publicationScope')
            field.accessible = true
            assertNull(((ThreadLocal) field.get(page)).get())
        }
    }

    @Test
    void capabilityUsesActualHmacParserAndRejectsNoncanonicalExpiredOrChangedRevision() {
        byte[] callerKey = new byte[32]
        WikiShareCapability capability = new WikiShareCapability(callerKey, 'ibizplm/wiki_public')
        long now = 1700000000L
        String token = capability.issue('space', 'share', 'a' * 32, now)
        Arrays.fill(callerKey, (byte) 1)
        assertEquals(token, capability.issue('space', 'share', 'a' * 32, now))
        capability.verify(token, 'space', 'share', 'a' * 32, now)
        assertThrows(SecurityException) {
            new WikiShareCapability(callerKey, 'ibizplm/wiki_public').verify(token, 'space', 'share', 'a' * 32, now)
        }
        for (String invalid : [token + '=', token + '.extra', token.replace('.', '..'), ''])
            assertThrows(SecurityException) { capability.verify(invalid, 'space', 'share', 'a' * 32, now) }
        assertThrows(SecurityException) { capability.verify(token, 'space', 'share', 'b' * 32, now) }
        assertThrows(SecurityException) { capability.verify(token, 'space', 'share', 'a' * 32, now + 600) }
        assertThrows(SecurityException) { capability.verify(token, 'page', 'share', 'a' * 32, now) }
        assertThrows(SecurityException) { capability.verify(token, 'space', 'other', 'a' * 32, now) }
        assertThrows(SecurityException) { capability.verify(token, 'space', 'share', 'a' * 32, now - 1) }
        assertThrows(SecurityException) {
            new WikiShareCapability(new byte[32], 'other/wiki_public').verify(token, 'space', 'share', 'a' * 32, now)
        }
        assertThrows(SecurityException) { new WikiShareCapability(new byte[31], 'ibizplm/wiki_public') }
        assertTrue(WikiShareCapability.equalPassword("\u4e2d\u6587\ud83d\ude42e\u0301", "\u4e2d\u6587\ud83d\ude42e\u0301"))
        assertFalse(WikiShareCapability.equalPassword('old', 'new'))
    }

    @Test
    void actualOverlayGroovyRevisionScriptsStripCreatePreserveUnrelatedAndRegenerateIdenticalUpdates() {
        String overlay = System.getProperty('wiki.publication.testOverlay')
        assertNotNull(overlay, 'Explicit private overlay is required; never read or load live model into a runtime')
        for (String entity : ['article_page', 'shared_space', 'space']) {
            def parse = { String name ->
                File file = new File(overlay, "plm/model/PSMODULES/Wiki/PSDATAENTITIES/${entity}/PSDELOGICS/${name}.json")
                new JsonSlurper().parse(file).getPSDELogicNodes.find { it.codeName == 'Revision' }.code
            }
            def run = { String code, EntityDTO dto ->
                def bridge = [param: { String ignored -> [getReal: { -> dto }] }]
                new GroovyShell(new Binding([logic: bridge])).evaluate(code)
            }
            EntityDTO create = row([id: 'new', is_shared: '1', share_revision: 'forged'])
            run(parse('strip_share_revision'), create)
            assertFalse(create.contains('share_revision'))
            EntityDTO unrelated = row([id: 'one', name: 'ordinary edit', share_revision: 'forged'])
            Map stored = [share_revision: 'a' * 32, name: 'old']
            run(parse('bump_share_revision'), unrelated)
            unrelated.any().each { key, value -> stored[key] = value }
            assertEquals('a' * 32, stored.share_revision)
            EntityDTO sharing = row([id: 'one', is_shared: '1', share_revision: 'forged'])
            run(parse('bump_share_revision'), sharing)
            String first = sharing.get('share_revision')
            assertTrue(first ==~ /[a-f0-9]{32}/)
            run(parse('bump_share_revision'), sharing)
            assertNotEquals(first, sharing.get('share_revision'))
            // A controlled thrown-write rollback is not proof of the native JDBC transaction.
            Map before = new LinkedHashMap(stored)
            try { throw new RuntimeException('controlled write refused') }
            catch (RuntimeException ignored) { stored = new LinkedHashMap(before) }
            assertEquals(before, stored)
        }
    }

    @Test
    void actualVisibilityPredicateRejectsMovedDeletedDraftCycleAndSubsetEscape() {
        Map authority = [share_id: 'root', share_space_id: 'space', share_revision: 'a' * 32,
            space_revision: null, share_enabled: '1', share_subset: '1',
            share_deleted: 0, share_archived: 0, space_deleted: 0, space_archived: 0, unexpired: 1]
        Map root = [id: 'root', space_id: 'space', parent_id: null, is_published: 1, is_deleted: 0, is_archived: 0]
        Map child = [id: 'child', space_id: 'space', parent_id: 'root', is_published: 1, is_deleted: 0, is_archived: 0]
        assertEquals(['root', 'child'] as Set,
                WikiPublicationRepository.visible([authority: authority, pages: [root, child]], 'page'))
        for (Map mutation : [[space_id: 'other'], [is_published: 0], [is_deleted: 1],
            [is_archived: 1], [parent_id: 'child'], [parent_id: 'missing']]) {
            assertFalse(WikiPublicationRepository.visible(
                    [authority: authority, pages: [root, child + mutation]], 'page').contains('child'))
        }
        Map custom = authority + [share_id: 'space', share_enabled: '2', share_pages: 'child']
        assertEquals(['child'] as Set,
                WikiPublicationRepository.visible([authority: custom, pages: [root, child]], 'space'))
        for (Map mutation : [[parent_id: 'child'], [parent_id: 'missing'], [is_published: 0],
                [space_id: 'other'], [is_deleted: 1], [is_archived: 1]]) {
            assertTrue(WikiPublicationRepository.visible(
                    [authority: custom, pages: [root + mutation, child]], 'space').isEmpty())
        }
        String first = WikiPublicationRepository.capabilityRevision([authority: authority])
        assertNotEquals(first, WikiPublicationRepository.capabilityRevision(
                [authority: authority + [space_revision: 'b' * 32]]))
        assertThrows(SecurityException) {
            WikiPublicationRepository.visible([authority: authority + [share_revision: null], pages: [root]], 'page')
        }
        for (Map badRoot : [[parent_id: 'root'], [parent_id: 'missing'], [is_published: 0],
                [is_deleted: null], [is_archived: 1]]) {
            assertThrows(SecurityException) {
                WikiPublicationRepository.visible([authority: authority, pages: [root + badRoot, child]], 'page')
            }
        }
    }

    private static ResultSet results(List<Map> rows) {
        int index = -1
        boolean nullValue = false
        (ResultSet) proxy(ResultSet) { name, args ->
            if (name == 'next') return ++index < rows.size()
            if (name == 'close') return null
            if (name == 'wasNull') return nullValue
            Object value = rows[index][args[0]]
            nullValue = value == null
            if (name == 'getString') return value == null ? null : value.toString()
            if (name == 'getInt') return value == null ? 0 : ((Number) value).intValue()
            if (name == 'getLong') return value == null ? 0L : ((Number) value).longValue()
            if (name == 'getObject') return value
            if (name == 'getCharacterStream') return value == null ? null : new StringReader(value.toString())
            throw new AssertionError('Unexpected ResultSet operation: ' + name)
        }
    }

    private static Map jdbcFixture(Map options = [:]) {
        List events = []
        Map state = [autoCommit: true, readOnly: false, isolation: Connection.TRANSACTION_READ_COMMITTED,
            timeout: 0] + (options.initial ?: [:])
        String url = 'jdbc:mysql://fixture.invalid/plm'
        int major = options.containsKey('major') ? options.major : 5
        int minor = options.containsKey('minor') ? options.minor : 7
        String version = options.containsKey('version') ? options.version : '5.7.41-log'
        int caseMode = options.containsKey('caseMode') && options.caseMode != null ? options.caseMode : 1
        Map physical = options.physical ?: (caseMode == 0 ? [PAGE: 'PAGE', SPACE: 'SPACE'] : [PAGE: 'page', SPACE: 'space'])
        List<String> queries = []
        DatabaseMetaData metadata = (DatabaseMetaData) proxy(DatabaseMetaData) { name, args ->
            if (name == 'getURL') return options.metadataUrl ?: url
            if (name == 'getDatabaseProductName') return options.product ?: 'MySQL'
            if (name == 'getDatabaseMajorVersion') return major
            if (name == 'getDatabaseMinorVersion') return minor
            if (name == 'getDatabaseProductVersion') return version
            throw new AssertionError('Unexpected metadata operation: ' + name)
        }
        Connection connection = (Connection) proxy(Connection) { name, args ->
            events.add([name, args == null ? [] : args.toList()])
            switch (name) {
                case 'getAutoCommit': return state.autoCommit
                case 'isReadOnly': return state.readOnly
                case 'getTransactionIsolation': return state.isolation
                case 'getNetworkTimeout': return state.timeout
                case 'getMetaData': return metadata
                case 'setAutoCommit': state.autoCommit = args[0]; return null
                case 'setReadOnly': state.readOnly = args[0]; return null
                case 'setTransactionIsolation': state.isolation = args[0]; return null
                case 'setNetworkTimeout': state.timeout = args[1]; return null
                case 'rollback': return null
                case 'close': return null
                case 'prepareStatement':
                    String sql = args[0]
                    queries.add(sql)
                    Map parameters = [:]
                    return proxy(PreparedStatement) { method, values ->
                        if (method == 'setQueryTimeout') { assertEquals(3, values[0]); return null }
                        if (method in ['setString', 'setInt']) { parameters[values[0]] = values[1]; return null }
                        if (method == 'close') return null
                        if (method != 'executeQuery') throw new AssertionError('Unexpected statement operation: ' + method)
                        if (sql.startsWith('SELECT @@')) {
                            if (options.identityFailure) throw new java.sql.SQLException('controlled unavailable primary variable')
                            return results([[ro: options.replica ? 1 : 0,
                                sro: options.containsKey('superReadOnly') ? options.superReadOnly : 0,
                                sid: options.serverId ?: '00000000-0000-0000-0000-000000000000',
                                db: options.database ?: 'plm', tz: options.timeZone ?: '+00:00',
                                lctn: options.containsKey('caseMode') ? options.caseMode : caseMode,
                                version: options.serverVersion ?: version]])
                        }
                        if (sql.contains('information_schema.TABLES')) {
                            assertEquals('plm', parameters[1])
                            List<Map> rows = physical.values().collect {
                                [TABLE_SCHEMA: options.tableSchema ?: 'plm', TABLE_NAME: it,
                                    TABLE_TYPE: options.tableType ?: 'BASE TABLE', ENGINE: options.engine ?: 'InnoDB']
                            }
                            if (options.missingTable) rows.remove(1)
                            if (options.ambiguous) rows.add(rows[0] + [TABLE_NAME: 'page'])
                            return results(rows)
                        }
                        if (sql.contains('information_schema.COLUMNS')) {
                            assertEquals(['plm', physical.PAGE, physical.SPACE], [parameters[1], parameters[2], parameters[3]])
                            if (options.missingSchema) return results([])
                            List<Map> rows = [[physical.PAGE, 'SHARE_REVISION', 32], [physical.SPACE, 'SHARE_REVISION', 32],
                                [physical.PAGE, 'PUBLISH_FORMAT_TYPE', 60]].collect {
                                [TABLE_SCHEMA: options.columnSchema ?: 'plm', TABLE_NAME: it[0],
                                    COLUMN_NAME: options.lowerColumns ? it[1].toLowerCase(Locale.ROOT) : it[1],
                                    DATA_TYPE: 'varchar', CHARACTER_MAXIMUM_LENGTH: it[2],
                                    IS_NULLABLE: 'YES', COLUMN_DEFAULT: null, EXTRA: '', GENERATION_EXPRESSION: '']
                            }
                            if (options.columnMutation) rows[0] = rows[0] + options.columnMutation
                            if (options.duplicateColumn) rows.add(rows[0])
                            return results(rows)
                        }
                        assertTrue(sql.contains('FROM `plm`.`' + physical.PAGE + '` s'))
                        assertTrue(sql.contains('JOIN `plm`.`' + physical.SPACE + '` x'))
                        assertTrue(sql.contains('LEFT JOIN `plm`.`' + physical.PAGE + '` p'))
                        assertEquals('share', parameters[1])
                        assertEquals(513, parameters[2])
                        if (options.queryFailure) throw new IllegalStateException('controlled SQL failure')
                        return results([[share_id: 'share', share_space_id: 'space',
                            share_revision: 'a' * 32, space_revision: null, share_enabled: '1',
                            share_password: null, share_pages: null, share_subset: '1', unexpired: 1,
                            share_deleted: 0, share_archived: 0, space_deleted: 0, space_archived: 0,
                            server_now: 1700000000L, id: 'share', space_id: 'space', parent_id: null,
                            publish_name: 'title', publish_content: 'body', publish_format_type: 'MD',
                            is_published: 1, is_deleted: 0, is_archived: 0]])
                    }
            }
            throw new AssertionError('Unexpected connection operation: ' + name)
        }
        [connection: connection, events: events, state: state, url: url, queries: queries]
    }

    private static Map readFixture(Map fixture) {
        def boundary = WikiPublicationRepository.getDeclaredMethod('readSnapshot',
            Connection, String, String, String, String, String, String)
        boundary.accessible = true
        try {
            return (Map) boundary.invoke(null, fixture.connection, 'page', 'share', fixture.url,
                '00000000-0000-0000-0000-000000000000', 'plm', '+00:00')
        } catch (java.lang.reflect.InvocationTargetException error) { throw error.cause }
    }

    @Test
    void actualPrivateJdbcBoundaryRollsBackOnlyItsOwnTransactionAndAlwaysCloses() {
        Map accepted = jdbcFixture()
        assertEquals('body', readFixture(accepted).pages[0].publish_content)
        String publicationSql = accepted.queries[-1]
        assertTrue(publicationSql.startsWith('SELECT s.ID AS share_id, s.SPACE_ID AS share_space_id,'
            + ' s.SHARE_REVISION AS share_revision,'))
        assertTrue(publicationSql.contains(' p.PUBLISH_FORMAT_TYPE AS publish_format_type FROM `plm`.`page` s'))
        assertTrue(publicationSql.endsWith(' WHERE s.ID=? ORDER BY p.ID LIMIT ?'))
        assertEquals(1, accepted.events.count { it[0] == 'rollback' })
        assertEquals('close', accepted.events[-1][0])
        assertEquals([autoCommit: true, readOnly: false, isolation: Connection.TRANSACTION_READ_COMMITTED, timeout: 0],
            accepted.state)
        for (Map options : [[queryFailure: true], [replica: true], [missingSchema: true],
                [product: 'PostgreSQL'], [initial: [autoCommit: false]]]) {
            Map refused = jdbcFixture(options)
            assertThrows(SecurityException) { readFixture(refused) }
            assertEquals('close', refused.events[-1][0])
            assertEquals(options.initial || options.product ? 0 : 1,
                refused.events.count { it[0] == 'rollback' })
            assertFalse(refused.events.any { it[0] == 'commit' })
            if (options.initial) assertFalse(refused.events.any { it[0].startsWith('set') })
        }
    }

    @Test
    void retainedMySQL57PatchesPassRealRepositoryProbesAndMalformedMetadataDoesNot() {
        for (Map server : [[major: 5, minor: 7, version: '5.7.26'],
                [major: 5, minor: 7, version: '5.7.41'], [major: 5, minor: 7, version: '5.7.41-log'],
                [major: 8, minor: 0, version: '8.0.11']]) {
            Map fixture = jdbcFixture(server)
            assertEquals('body', readFixture(fixture).pages[0].publish_content)
            assertEquals(4, fixture.queries.size())
            assertTrue(fixture.queries[0].contains('@@super_read_only'))
        }
        for (Map server : [[version: '5.7.25'], [version: '5.7.026'], [version: '5.7.41-MariaDB'],
                [version: null], [major: 5, minor: 6, version: '5.7.41'],
                [major: 8, minor: 0, version: '8.0.10'], [major: 9, minor: 0, version: '9.0.1'],
                [metadataUrl: 'jdbc:mysql://other.invalid/plm']]) {
            Map refused = jdbcFixture(server)
            assertThrows(SecurityException) { readFixture(refused) }
            assertTrue(refused.queries.isEmpty())
            assertEquals('close', refused.events[-1][0])
        }
    }

    @Test
    void mysql57StillRequiresEveryPrimaryVariableIdentitySchemaAndAuthorityProbe() {
        for (Map options : [[identityFailure: true], [replica: true], [superReadOnly: 1], [superReadOnly: null],
                [serverId: '11111111-1111-1111-1111-111111111111'], [database: 'other'],
                [timeZone: '+08:00'], [serverVersion: '5.7.26'], [missingSchema: true]]) {
            Map refused = jdbcFixture(options + [major: 5, minor: 7, version: '5.7.41'])
            assertThrows(SecurityException) { readFixture(refused) }
            assertFalse(refused.queries.any { it.startsWith('SELECT s.ID') })
            assertEquals(1, refused.events.count { it[0] == 'rollback' })
            assertEquals('close', refused.events[-1][0])
        }
    }

    @Test
    void nativePhysicalMappingSupportsLowercaseMode1AndExactMode0WithoutCaseCollisions() {
        for (Map options : [[caseMode: 1], [caseMode: 0], [caseMode: 1, lowerColumns: true]]) {
            assertEquals('body', readFixture(jdbcFixture(options)).pages[0].publish_content)
        }
        for (Map options : [[caseMode: 0, physical: [PAGE: 'page', SPACE: 'space']],
                [caseMode: 1, physical: [PAGE: 'PAGE', SPACE: 'SPACE']],
                [caseMode: 0, physical: [PAGE: 'Page', SPACE: 'SPACE']],
                [caseMode: 0, ambiguous: true], [caseMode: 2], [caseMode: null],
                [missingTable: true], [tableSchema: 'other'], [engine: 'MyISAM'], [tableType: 'VIEW'],
                [columnSchema: 'other'], [duplicateColumn: true],
                [columnMutation: [TABLE_NAME: 'PAGE']], [columnMutation: [DATA_TYPE: 'text']],
                [columnMutation: [CHARACTER_MAXIMUM_LENGTH: 33]], [columnMutation: [IS_NULLABLE: 'NO']],
                [columnMutation: [COLUMN_DEFAULT: 'forged']], [columnMutation: [EXTRA: 'VIRTUAL GENERATED']],
                [columnMutation: [GENERATION_EXPRESSION: '1']]]) {
            Map refused = jdbcFixture(options)
            assertThrows(SecurityException) { readFixture(refused) }
            assertFalse(refused.queries.any { it.startsWith('SELECT s.ID') })
        }
    }

    static class ServiceProbe extends WikiPublicationService {
        IServiceSystemRuntime system
        int accessCalls
        int preparationCalls
        boolean rejectAtProxy
        boolean nativePreparation
        IUserContext preparedContext

        void useNativePreparation() {
            nativePreparation = true
            setEnableAnonymousUser(true)
        }

        @Override
        IServiceSystemRuntime getSystemRuntime() { system }

        @Override
        protected void testAccessUser() {
            accessCalls++
            if (rejectAtProxy) throw new SecurityException('controlled inherited access refusal')
            super.testAccessUser()
        }

        @Override
        protected IUserContext prepareAccessUser() {
            preparationCalls++
            if (nativePreparation) {
                preparedContext = super.prepareAccessUser()
                return preparedContext
            }
            UserContext.setCurrent(null)
            throw new SecurityException('controlled native preparation failure')
        }

        Object mappedProxy(ISysServiceAPIRequestMappingAdapter adapter) {
            prepareProxyObject()
            registerMapping(adapter, getClass())
            return getProxyObject()
        }
    }

    @Test
    void realInheritedProxyCallsAccessThenNativePreparationAndRestoresOriginalOnThrow() {
        SystemRuntimeSetting settings = publicationSettings()
        IServiceSystemRuntime runtime = (IServiceSystemRuntime) proxy(IServiceSystemRuntime) { name, args ->
            name == 'getSystemRuntimeSetting' ? settings : null
        }
        ServiceProbe service = new ServiceProbe(system: runtime)
        List methods = []
        ISysServiceAPIRequestMappingAdapter adapter = (ISysServiceAPIRequestMappingAdapter) proxy(ISysServiceAPIRequestMappingAdapter) { name, args ->
            if (name != 'registerMapping' || args.length != 3) return null
            java.lang.reflect.Method method = (java.lang.reflect.Method) args[2]
            RequestMapping annotation = method.getAnnotation(RequestMapping)
            if (annotation == null) return null
            methods.add([verb: annotation.method()[0].name(), path: annotation.value()[0]])
            return RequestMappingInfo.paths(annotation.value()).methods(annotation.method()).build()
        }
        Object mapped = service.mappedProxy(adapter)
        assertEquals(4, methods.size())
        HttpServletRequest request = (HttpServletRequest) proxy(HttpServletRequest) { name, args ->
            name == 'getMethod' ? 'GET' : name == 'getParameterMap' ? [:]
                : name == 'getContentLengthLong' ? 0L : name == 'getAttribute' ? 'native-filter' : null
        }
        IUserContext prior = UserContext.getCurrent()
        IUserContext expected = (IUserContext) proxy(IUserContext) { name, args -> null }
        try {
            UserContext.setCurrent(expected)
            assertThrows(Throwable) { mapped.check('space', 'share', request) }
            assertEquals(1, service.accessCalls)
            assertEquals(1, service.preparationCalls)
            assertSame(expected, UserContext.getCurrent())
            service.rejectAtProxy = true
            assertThrows(Throwable) { mapped.check('space', 'share', request) }
            assertEquals(2, service.accessCalls)
            assertEquals(1, service.preparationCalls)
        } finally { UserContext.setCurrent(prior) }
    }

    @Test
    void nativePreparationCreatesFrameworkGuestAndBoundaryRestoresAuthenticatedContext() {
        SystemRuntimeSetting settings = publicationSettings()
        IEmployeeContext guest = (IEmployeeContext) proxy(IEmployeeContext) { name, args ->
            name == 'isAnonymoususer' ? true : null
        }
        IServiceSystemRuntime runtime = (IServiceSystemRuntime) proxy(IServiceSystemRuntime) { name, args ->
            name == 'getSystemRuntimeSetting' ? settings : name == 'createAnonymousUserContext' ? guest : null
        }
        HttpServletRequest request = (HttpServletRequest) proxy(HttpServletRequest) { name, args ->
            name == 'getMethod' ? 'GET' : name == 'getParameterMap' ? [:]
                : name == 'getContentLengthLong' ? 0L
                : name == 'getAttribute' && args[0] == ISysUAAUtilRuntime.ATTRIBUTE_IGNOREAUTHPATTERN ? 'native-filter' : null
        }
        ServiceProbe service = new ServiceProbe(system: runtime)
        service.useNativePreparation()
        IUserContext prior = UserContext.getCurrent()
        def priorAttributes = RequestContextHolder.getRequestAttributes()
        IUserContext authenticated = (IUserContext) proxy(IUserContext) { name, args -> null }
        try {
            UserContext.setCurrent(authenticated)
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request))
            // Missing HMAC config denies after actual native preparation, before datasource acquisition.
            assertThrows(Throwable) { service.check('space', 'share', request) }
            assertSame(guest, service.preparedContext)
            assertSame(authenticated, UserContext.getCurrent())
        } finally {
            RequestContextHolder.setRequestAttributes(priorAttributes)
            UserContext.setCurrent(prior)
        }
    }

    @Test
    void actualNativeSettingsRequireBooleanTrueIncludingAbsentStringsAndNumericOne() {
        def readFlag = WikiPublicationService.getDeclaredMethod('strictFlag', String)
        readFlag.accessible = true
        for (Object flag : [true, false, null, 'true', 'false', '1', 1]) {
            SystemRuntimeSetting settings = new SystemRuntimeSetting(null, [:])
            for (String key : ['enabled', 'singleNodeDeployment']) settings.setParam('wiki.publication.' + key, flag)
            IServiceSystemRuntime runtime = (IServiceSystemRuntime) proxy(IServiceSystemRuntime) { name, args ->
                name == 'getSystemRuntimeSetting' ? settings : null
            }
            ServiceProbe service = new ServiceProbe(system: runtime)
            assertEquals(Boolean.TRUE.equals(flag), readFlag.invoke(service, 'enabled'))
            assertEquals(Boolean.TRUE.equals(flag), readFlag.invoke(service, 'singleNodeDeployment'))
            if (flag in ['true', '1', 1]) assertTrue(settings.getParam('wiki.publication.enabled', false),
                'The native primitive overload coerces these; the production raw getter must not')
            HttpServletRequest request = (HttpServletRequest) proxy(HttpServletRequest) { name, args ->
                name == 'getMethod' ? 'GET' : name == 'getParameterMap' ? [:]
                    : name == 'getContentLengthLong' ? 0L : name == 'getAttribute' ? 'native-filter' : null
            }
            assertThrows(SysServiceAPIRuntimeException) { service.check('space', 'share', request) }
            assertEquals(Boolean.TRUE.equals(flag) ? 1 : 0, service.preparationCalls)
        }
        IServiceSystemRuntime unavailable = (IServiceSystemRuntime) proxy(IServiceSystemRuntime) { name, args ->
            throw new IllegalStateException('controlled setting read failure')
        }
        assertFalse((Boolean) readFlag.invoke(new ServiceProbe(system: unavailable), 'enabled'))
    }

    @Test
    void malformedRequestsDenyBeforeGuestPreparationWithActualNativeSettings() {
        SystemRuntimeSetting settings = publicationSettings()
        IServiceSystemRuntime runtime = (IServiceSystemRuntime) proxy(IServiceSystemRuntime) { name, args ->
            name == 'getSystemRuntimeSetting' ? settings : null
        }
        ServiceProbe service = new ServiceProbe(system: runtime)
        for (String invalid : ['{"q":"ok","arbitrary":"escape"}', '{"page":1.5}', '{"size":51}', '{"q":["nested"]}', '[]']) {
            assertThrows(Throwable) { service.search('space', 'share', bodyRequest(invalid)) }
        }
        assertEquals(0, service.preparationCalls)
    }

    @Test
    void nativeLocaleResolutionAndActualResponseHandlerKeepGenericTyped403InBothLanguages() {
        def priorLocale = LocaleContextHolder.getLocaleContext()
        try {
            for (Locale locale : [Locale.SIMPLIFIED_CHINESE, Locale.ENGLISH]) {
                HttpServletRequest request = (HttpServletRequest) proxy(HttpServletRequest) { name, args ->
                    name == 'getLocale' ? locale : name == 'getLocales' ? Collections.enumeration([locale]) : null
                }
                // Controlled DispatcherServlet-equivalent binding, not an HTTP/browser acceptance claim.
                Locale resolved = new AcceptHeaderLocaleResolver().resolveLocale(request)
                LocaleContextHolder.setLocale(resolved)
                SystemRuntimeSetting disabled = new SystemRuntimeSetting(null, [:])
                IServiceSystemRuntime runtime = (IServiceSystemRuntime) proxy(IServiceSystemRuntime) { name, args ->
                    name == 'getSystemRuntimeSetting' ? disabled : null
                }
                SysServiceAPIRuntimeException error = assertThrows(SysServiceAPIRuntimeException) {
                    new ServiceProbe(system: runtime).check('space', 'share', request)
                }
                def response = new ResponseExceptionHandler().getResponseEntity(error)
                assertEquals(403, response.statusCodeValue)
                assertEquals('SysServiceAPIRuntimeException', response.body.get('type').asText())
                assertEquals(Errors.ACCESSDENY, response.body.get('code').asInt())
                assertEquals(locale.language == 'zh' ? '\u65e0\u6743\u8bbf\u95ee\u5171\u4eab\u5185\u5bb9' : 'Publication denied',
                    response.body.get('message').asText())
                assertNull(error.cause)
                assertEquals(['type', 'code', 'message'] as Set, response.body.fieldNames().toList() as Set)
            }
        } finally { LocaleContextHolder.setLocaleContext(priorLocale) }
    }

    @Test
    void actualBoundedRequestParserRejectsExtraNestedDuplicateTrailingAndOversizedBodies() {
        def method = WikiPublicationService.getDeclaredMethod('body', HttpServletRequest, Set)
        method.accessible = true
        def parse = { String text, long length = -1L ->
            try { return method.invoke(null, bodyRequest(text, length), ['q', 'page', 'size'] as Set) }
            catch (java.lang.reflect.InvocationTargetException error) { throw error.cause }
        }
        String unicode = "\u4e2d\u6587\ud83d\ude42e\u0301"
        assertEquals([q: unicode, page: 0, size: 20], parse(groovy.json.JsonOutput.toJson([q: unicode, page: 0, size: 20])))
        for (String invalid : ['[]', '{}{}', '{"q":"a","q":"b"}', '{"q":{}}', '{"q":[]}',
                '{"q":true}', '{"extra":"x"}', '{"page":2147483648}', '{"q":', '{"q":"' + ('x' * 4096) + '"}']) {
            assertThrows(Exception) { parse(invalid) }
        }
        assertThrows(SecurityException) { parse('{}', 4097L) }
    }
}
