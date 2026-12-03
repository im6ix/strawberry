package ai.strawberry.browse

data class PageText(
    val title: String,
    val text: String,
    val links: List<LinkRef>,
)

data class LinkRef(
    val text: String,
    val url: String,
)

data class ExtractedPage(
    val pageId: String,
    val url: String,
    val title: String,
    val text: String,
    val links: List<LinkRef>,
)
