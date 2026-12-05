package cn.ibizlab.plm.wiki.publication

final class WikiPublicationMapper {
    private WikiPublicationMapper() {}

    static WikiPublicationDTO publication(Map row, Set<String> visibleIds) {
        if (!(row.publish_name instanceof String) || !(row.publish_content instanceof String)
                || !['MD', 'HTML', 'EXCEL'].contains(row.publish_format_type)) {
            throw new SecurityException('Publication unavailable')
        }
        String id = WikiShareCapability.nativeId(row.id)
        String space = WikiShareCapability.nativeId(row.space_id)
        String parent = row.parent_id == null ? null : WikiShareCapability.nativeId(row.parent_id)
        if (!visibleIds.contains(parent)) parent = null
        return new WikiPublicationDTO(id, space, parent, (String) row.publish_name,
                (String) row.publish_content, (String) row.publish_format_type)
    }
}
