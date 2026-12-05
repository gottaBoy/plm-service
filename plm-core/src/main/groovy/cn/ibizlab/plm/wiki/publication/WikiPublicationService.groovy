package cn.ibizlab.plm.wiki.publication

import java.time.Instant
import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import javax.servlet.http.HttpServletRequest
import net.ibizsys.central.cloud.core.service.SysRestServiceAPIRuntimeBase
import net.ibizsys.central.cloud.core.sysutil.ISysUAAUtilRuntime
import net.ibizsys.central.service.SysServiceAPIRuntimeException
import net.ibizsys.runtime.security.UserContext
import net.ibizsys.runtime.util.Errors
import org.springframework.http.ResponseEntity
import org.springframework.context.i18n.LocaleContextHolder
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestMethod

class WikiPublicationService extends SysRestServiceAPIRuntimeBase {
    private static final JsonFactory JSON = new JsonFactory().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
    private static final int MAX_REQUEST_BYTES = 4096
    private final long[] windows = new long[64]
    private final int[] attempts = new int[64]
    private long globalWindow = -1
    private int globalAttempts = 0
    private long requestWindow = -1
    private int requestCount = 0

    @Override
    protected void registerIgnoreAuthPatterns() {
        if (strictFlag('enabled'))
            super.registerIgnoreAuthPatterns()
    }

    private boolean strictFlag(String name) {
        try {
            Object value = getSystemRuntime().getSystemRuntimeSetting().getParam('wiki.publication.' + name)
            return Boolean.TRUE.equals(value)
        } catch (Exception ignored) { return false }
    }

    private void configured() {
        if (!strictFlag('enabled') || !strictFlag('singleNodeDeployment'))
            throw new SecurityException('Publication unavailable')
    }

    private static String denialMessage() {
        return LocaleContextHolder.getLocale().getLanguage() == 'zh'
                ? '\u65e0\u6743\u8bbf\u95ee\u5171\u4eab\u5185\u5bb9' : 'Publication denied'
    }

    // Fixed-size conservative buckets provide per-node protection, not a distributed limiter.
    private synchronized void admissionLimit(String remote, long now) {
        long minute = Math.floorDiv(now, 60L)
        if (globalWindow != minute) { globalWindow = minute; globalAttempts = 0 }
        int bucket = Math.floorMod(remote == null ? 0 : remote.hashCode(), windows.length)
        if (windows[bucket] != minute) { windows[bucket] = minute; attempts[bucket] = 0 }
        if (globalAttempts >= 30 || attempts[bucket] >= 5) throw new SecurityException('Publication denied')
        globalAttempts++
        attempts[bucket]++
    }

    private synchronized void requestLimit(long now) {
        long minute = Math.floorDiv(now, 60L)
        if (requestWindow != minute) { requestWindow = minute; requestCount = 0 }
        if (requestCount >= 120) throw new SecurityException('Publication denied')
        requestCount++
    }

    private WikiShareCapability capabilities() {
        String encoded = getSystemRuntime().getSystemRuntimeSetting()
                .getParam('wiki.publication.hmacKeyBase64', (String) null)
        if (encoded == null || encoded.length() > 128) throw new SecurityException('Publication unavailable')
        byte[] key = Base64.decoder.decode(encoded)
        if (Base64.encoder.encodeToString(key) != encoded) throw new SecurityException('Publication unavailable')
        return new WikiShareCapability(key, getSystemRuntime().getDeploySystemId() + '/wiki_public')
    }

    private Object boundary(HttpServletRequest request, String verb, String kind, String share,
            Closure validation, Closure action) {
        def original = UserContext.getCurrent()
        try {
            configured()
            requestLimit(Instant.now().epochSecond)
            if (request.getMethod() != verb || !request.getParameterMap().isEmpty()
                    || verb == 'GET' && (request.getContentLengthLong() > 0
                        || request.getHeader('Transfer-Encoding') != null))
                throw new SecurityException('Invalid publication request')
            WikiShareCapability.kind(kind)
            WikiShareCapability.nativeId(share)
            validation.call()
            // The native ignore-pattern filter, not a header or DTO field, admits the guest request.
            if (request.getAttribute(ISysUAAUtilRuntime.ATTRIBUTE_IGNOREAUTHPATTERN) == null)
                throw new SecurityException('Publication denied')
            prepareAccessUser()
            WikiShareCapability capability = capabilities()
            Map snapshot = new WikiPublicationRepository(getSystemRuntime()).snapshot(kind, share)
            long now = Instant.now().epochSecond
            if (Math.abs(((Number) snapshot.authority.server_now).longValue() - now) > 30)
                throw new SecurityException('Publication unavailable')
            Set<String> visible = WikiPublicationRepository.visible(snapshot, kind)
            return ResponseEntity.ok().header('Cache-Control', 'no-store')
                    .header('Pragma', 'no-cache').body(action.call(snapshot, visible, capability, now))
        } catch (Exception ignored) {
            throw new SysServiceAPIRuntimeException(this, denialMessage(), Errors.ACCESSDENY)
        } finally {
            UserContext.setCurrent(original)
        }
    }

    private static Map body(HttpServletRequest request, Set<String> allowed) {
        if (request.getContentType()?.split(';', 2)?.getAt(0)?.trim()?.toLowerCase(Locale.ROOT) != 'application/json'
                || request.getContentLengthLong() > MAX_REQUEST_BYTES)
            throw new SecurityException('Invalid publication request')
        ByteArrayOutputStream bytes = new ByteArrayOutputStream()
        InputStream input = request.getInputStream()
        byte[] buffer = new byte[1024]
        int count
        while ((count = input.read(buffer, 0, Math.min(buffer.length, MAX_REQUEST_BYTES + 1 - bytes.size()))) != -1) {
            if (count > MAX_REQUEST_BYTES - bytes.size()) throw new SecurityException('Invalid publication request')
            bytes.write(buffer, 0, count)
        }
        JsonParser parser = JSON.createParser(bytes.toByteArray())
        try {
            if (parser.nextToken() != JsonToken.START_OBJECT) throw new SecurityException('Invalid publication request')
            Map values = [:]
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (parser.currentToken() != JsonToken.FIELD_NAME) throw new SecurityException('Invalid publication request')
                String name = parser.getCurrentName()
                if (!allowed.contains(name) || values.containsKey(name)) throw new SecurityException('Invalid publication request')
                JsonToken token = parser.nextToken()
                if (token == JsonToken.VALUE_STRING) values[name] = parser.getText()
                else if (token == JsonToken.VALUE_NUMBER_INT) values[name] = parser.getIntValue()
                else if (token == JsonToken.VALUE_NULL) values[name] = null
                else throw new SecurityException('Invalid publication request')
            }
            if (parser.nextToken() != null) throw new SecurityException('Invalid publication request')
            return values
        } finally { parser.close() }
    }

    private static void authorize(HttpServletRequest request, Map snapshot, WikiShareCapability capability,
            String kind, String share, long now) {
        capability.verify(request.getHeader('X-Wiki-Share-Capability'), kind, share,
                WikiPublicationRepository.capabilityRevision(snapshot), now)
    }

    @RequestMapping(method = RequestMethod.GET, value = '/shares/{kind}/{share}/check')
    Object check(@PathVariable('kind') String kind, @PathVariable('share') String share,
            HttpServletRequest request) {
        return boundary(request, 'GET', kind, share, {}) { Map snapshot, Set visible, WikiShareCapability c, long now ->
            [effective: 1, password_required: snapshot.authority.share_password != null]
        }
    }

    @RequestMapping(method = RequestMethod.POST, value = '/shares/{kind}/{share}/admit')
    Object admit(@PathVariable('kind') String kind, @PathVariable('share') String share,
            HttpServletRequest request) {
        Map values
        return boundary(request, 'POST', kind, share, {
            values = body(request, ['password'] as Set)
            if (values.password != null && (!(values.password instanceof String) || values.password.length() > 256))
                throw new SecurityException('Invalid publication request')
            admissionLimit(request.getRemoteAddr(), Instant.now().epochSecond)
        }) { Map snapshot, Set visible, WikiShareCapability c, long now ->
            Object stored = snapshot.authority.share_password
            if (stored != null) {
                def translator = getSystemRuntime().getSysTranslatorRuntime(
                        getSystemRuntime().getPSSystemService().getPSSysTranslator('encrypt', false))
                Object actual = translator.translate(stored, false)
                if (!(values.password instanceof String) || !(actual instanceof String)
                        || !WikiShareCapability.equalPassword((String) values.password, (String) actual))
                    throw new SecurityException('Publication denied')
            } else if (values.password != null) throw new SecurityException('Publication denied')
            [capability: c.issue(kind, share, WikiPublicationRepository.capabilityRevision(snapshot), now), expires_in: 600]
        }
    }

    @RequestMapping(method = RequestMethod.GET, value = '/shares/{kind}/{share}/pages/{page}')
    Object publication(@PathVariable('kind') String kind, @PathVariable('share') String share,
            @PathVariable('page') String page, HttpServletRequest request) {
        return boundary(request, 'GET', kind, share, { WikiShareCapability.nativeId(page) }) {
            Map snapshot, Set visible, WikiShareCapability c, long now ->
            authorize(request, snapshot, c, kind, share, now)
            if (!visible.contains(page)) throw new SecurityException('Publication denied')
            WikiPublicationMapper.publication((Map) snapshot.pages.find { it.id == page }, visible)
        }
    }

    @RequestMapping(method = RequestMethod.POST, value = '/shares/{kind}/{share}/pages/search')
    Object search(@PathVariable('kind') String kind, @PathVariable('share') String share,
            HttpServletRequest request) {
        Map values
        Object q, page, size
        return boundary(request, 'POST', kind, share, {
            values = body(request, ['q', 'page', 'size'] as Set)
            q = values.containsKey('q') ? values.q : ''
            page = values.containsKey('page') ? values.page : 0
            size = values.containsKey('size') ? values.size : 20
            if (!(q instanceof String) || q.length() > 200 || !(page instanceof Integer)
                    || !(size instanceof Integer) || page < 0 || page > 25 || size < 1 || size > 50)
                throw new SecurityException('Invalid publication request')
        }) { Map snapshot, Set visible, WikiShareCapability c, long now ->
            authorize(request, snapshot, c, kind, share, now)
            List<Map> rows = snapshot.pages.findAll { Map row -> visible.contains(row.id)
                && row.publish_name instanceof String && row.publish_name.contains(q) }.sort { it.id }
            int from = Math.min(rows.size(), page * size)
            int to = Math.min(rows.size(), from + size)
            rows.subList(from, to).collect { Map row -> WikiPublicationMapper.publication(row, visible) }
        }
    }
}
