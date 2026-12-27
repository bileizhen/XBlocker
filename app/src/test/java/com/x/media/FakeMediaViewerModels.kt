package com.x.media

import kotlinx.coroutines.flow.FakeStateFlow

internal class FakeHeavyNode(val a: Any?, val b: Any?, val c: Any?)

internal class FakeUser(
    private val id: String,
    private val screenName: String,
    private val name: String,
) {
    override fun toString(): String =
        "MinimalUser(id=$id, screenName=$screenName, name=$name, " +
            "profileImageUrl=https://pbs.twimg.com/profile_images/1/a_normal.jpg, " +
            "profileImageDarkUrl=null, verifiedType=null)"
}

internal class FakeCanonicalPost(
    val id: String,
    val media: List<Any>,
    val author: FakeUser,
) {
    override fun toString(): String = "CanonicalPost(id=$id, media=$media, author=$author)"
}

internal class FakeContextualPost(
    val canonicalPost: FakeCanonicalPost,
    val quotedPost: FakeContextualPost? = null,
)

internal class FakeGalleryState(
    val observedPost: FakeContextualPost?,
    val threadItems: List<FakeContextualPost> = emptyList(),
)

internal class FakeGalleryComponent(
    val depA: Any,
    val depB: Any,
    val depC: Any,
    val stateFlow: FakeStateFlow<FakeGalleryState>,
)

internal class FakeProgressEvent(val post: FakeContextualPost)

internal class FakeVideoTabComponent(
    val depA: Any,
    val depB: Any,
    val depC: Any,
    val active: FakeProgressEvent?,
    val feedFlow: FakeStateFlow<List<FakeContextualPost>>,
)

internal fun buildHeavyDiTree(depth: Int): Any =
    if (depth == 0) Any()
    else FakeHeavyNode(buildHeavyDiTree(depth - 1), buildHeavyDiTree(depth - 1), buildHeavyDiTree(depth - 1))

internal class FakeMediaEntity(
    val id: String,
    val url: String = "https://t.co/abc",
) {
    override fun toString(): String =
        "MediaEntity(id=$id, url=$url, displayUrl=pic.x.com/abc, expandedUrl=https://x.com/i/status/$id, startIdx=0, endIdx=10, grokPostId=null)"
}

internal class FakePostIdentifier(private val value: String) {
    override fun toString(): String = value
}

internal class FakeVideoRowData(
    val postId: Any,
    val text: String,
    val mediaEntities: List<Any>,
    val thumbnailUrl: String?,
    val durationString: String? = "0:14",
) {
    override fun toString(): String =
        "VideoRowData(postId=$postId, text=$text, displayTextRange=0..10, mediaEntities=$mediaEntities, " +
            "thumbnailUrl=$thumbnailUrl, durationString=$durationString, viewCount=8400, timestamp=2026-12-23T00:00:00Z)"
}

internal class FakeProfileVideoRowPresenter(
    val depA: Any,
    val contextualPost: FakeContextualPost,
    val depB: Any,
)

internal class FakeOnClickCapture(val presenter: Any) : () -> Unit {
    override fun invoke() {}
}
