package cn.ibizlab.plm.wiki.publication

import com.fasterxml.jackson.annotation.JsonAutoDetect
import com.fasterxml.jackson.annotation.JsonProperty

@JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.NONE,
        getterVisibility = JsonAutoDetect.Visibility.NONE,
        isGetterVisibility = JsonAutoDetect.Visibility.NONE,
        setterVisibility = JsonAutoDetect.Visibility.NONE)
final class WikiPublicationDTO {
    private final String id
    private final String spaceId
    private final String parentId
    private final String title
    private final String body
    private final String format

    WikiPublicationDTO(String id, String spaceId, String parentId, String title, String body, String format) {
        this.id = id
        this.spaceId = spaceId
        this.parentId = parentId
        this.title = title
        this.body = body
        this.format = format
    }

    @JsonProperty('id')
    String getId() { id }
    @JsonProperty('space_id')
    String getSpaceId() { spaceId }
    @JsonProperty('parent_id')
    String getParentId() { parentId }
    @JsonProperty('publish_name')
    String getPublishName() { title }
    @JsonProperty('publish_content')
    String getPublishContent() { body }
    @JsonProperty('publish_format_type')
    String getPublishFormatType() { format }
}
