package io.github.xblocker.hook

import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Modifier

class HostMediaSelectionTest {
    @Test fun selectsHighestMp4AndNeverAnHlsOrForeignHost() {
        val low = HostMediaSelection.Variant("https://video.twimg.com/ext_tw_video/1/vid/320x180/a.mp4", 256000, "video/mp4")
        val high = low.copy(url = "https://video.twimg.com/ext_tw_video/1/vid/1280x720/a.mp4", bitrate = 2176000)
        val list = listOf(high.copy(url = "https://evil.example/a.mp4", bitrate = 99999999), low,
            high.copy(url = "https://video.twimg.com/a.m3u8", mime = "application/x-mpegURL"), high)
        assertEquals(high, HostMediaSelection.highestMp4(list))
        assertNull(HostMediaSelection.highestMp4(listOf(list[0], list[2])))
    }
    @Test fun photosUseOriginalSizeAndPreserveFormat() {
        assertEquals("https://pbs.twimg.com/media/Abc?format=png&name=orig", HostMediaSelection.originalPhoto("https://pbs.twimg.com/media/Abc.png:large"))
        assertEquals("https://pbs.twimg.com/media/Def?format=webp&name=orig", HostMediaSelection.originalPhoto("https://pbs.twimg.com/media/Def?format=webp&name=small"))
    }
    @Test fun unsupportedModelsNeverDownloadAThumbnailAsVideo() {
        assertNull(HostMediaSelection.fromModel(null, schema()))
        assertNull(HostMediaSelection.fromModel("https://pbs.twimg.com/media/thumbnail.jpg", schema()))
    }

    @Test fun shuffledObfuscatedFieldNamesAreMatchedByTheirPrintedSemantics() {
        val image = Image("post-photo", "https://pbs.twimg.com/media/Photo.jpg")
        val found = HostMediaSelection.fromModel(image, schema())!!
        assertEquals("post-photo", found.mediaId)
        assertEquals("https://pbs.twimg.com/media/Photo?format=jpg&name=orig", found.url)
        assertEquals("image", found.type)
        assertEquals("post-photo", HostMediaSelection.mediaIdOf(image, schema()))
        assertFalse(HostMediaSelection.isVideoModel(image, schema()))
        val video = Video("v-123", image, listOf(VariantModel("video/mp4", 1000, "https://video.twimg.com/v.mp4")))
        assertEquals("v-123", HostMediaSelection.mediaIdOf(video, schema()))
        assertTrue(HostMediaSelection.isVideoModel(video, schema()))
    }

    @Test fun inheritedModelFieldsRetainTheirDeclaringOwner() {
        val found = HostMediaSelection.fromModel(LegacyImage("legacy", "https://pbs.twimg.com/media/Old.png"), schema())!!
        assertEquals("legacy", found.mediaId)
        assertTrue(found.url.endsWith("format=png&name=orig"))
    }

    @Test fun videoUsesItsOwnIdAndHighestProvenVariantNotItsPreview() {
        val preview = Image("thumbnail", "https://pbs.twimg.com/media/Preview.jpg")
        val video = Video("actual-video", preview, listOf(
            VariantModel("video/mp4", 256000, "https://video.twimg.com/a.mp4"),
            VariantModel("video/mp4", 2176000, "https://video.twimg.com/b.mp4"),
            VariantModel("application/x-mpegURL", 9999999, "https://video.twimg.com/c.m3u8")), "12345")
        val found = HostMediaSelection.fromModel(video, schema())!!
        assertEquals("actual-video", found.mediaId)
        assertEquals("12345", found.tweetId)
        assertEquals("https://video.twimg.com/b.mp4", found.url)
    }

    @Test fun missingMp4CannotFallBackToPreview() {
        val video = Video("v", Image("i", "https://pbs.twimg.com/media/P.jpg"), listOf(
            VariantModel("application/x-mpegURL", 1000000, "https://video.twimg.com/a.m3u8")))
        assertNull(HostMediaSelection.fromModel(video, schema()))
        assertSame(video, HostMediaSelection.findInCallback(Capture(video), schema()))
    }

    @Test fun foreignVariantAndDuplicateFieldValuesAreRejected() {
        assertNull(HostMediaSelection.fromModel(Video("v", null, listOf("https://video.twimg.com/a.mp4")), schema()))
        // Matching two candidate fields is ambiguous even when their values happen to be equal.
        val url = "https://pbs.twimg.com/media/P.jpg"
        assertNull(HostMediaSelection.fromModel(Image(url, url), schema()))
    }

    @Test fun nullableBitrateAndGifStaySupported() {
        val video = Gif("gif", listOf(VariantModel("video/mp4", null, "https://video.twimg.com/g.mp4")))
        assertEquals("https://video.twimg.com/g.mp4", HostMediaSelection.fromModel(video, schema())?.url)
    }

    @Test fun arbitraryAltTextPunctuationDoesNotBreakImageOrVideoSelection() {
        val image = Image("photo", "https://pbs.twimg.com/media/Alt.jpg", "an unmatched ( bracket, and imageUrl=fake")
        assertNotNull(HostMediaSelection.fromModel(image, schema()))
        val video = Video("video", image, listOf(VariantModel("video/mp4", 1000, "https://video.twimg.com/v.mp4")))
        assertEquals("https://video.twimg.com/v.mp4", HostMediaSelection.fromModel(video, schema())?.url)
    }

    @Test fun callbackNeverExpandsGalleryCollectionOrPicksBetweenDifferentModels() {
        val first = Image("one", "https://pbs.twimg.com/media/One.jpg")
        val visible = Image("two", "https://pbs.twimg.com/media/Two.jpg")
        assertSame(visible, HostMediaSelection.findInCallback(Capture(visible, listOf(first, visible)), schema()))
        assertNull(HostMediaSelection.findInCallback(Capture(first, visible), schema()))
        assertNull(HostMediaSelection.findInCallback(Capture(listOf(first, visible)), schema()))
    }

    @Test fun malformedOrOversizedDescriptionsFailClosed() {
        val invalid = object : Image("a", "https://pbs.twimg.com/media/A.jpg") {
            override fun toString() = "MediaContentImage(mediaId=a, mediaId=a, imageUrl=https://pbs.twimg.com/media/A.jpg)"
        }
        assertNull(HostMediaSelection.fromModel(invalid, schema()))
        assertNull(HostMediaSelection.fromModel(Image("a", "https://pbs.twimg.com/media/A.jpg", "a".repeat(65536)), schema()))
    }

    @Test fun discoveryCacheRoundTripPreservesCandidateOwnersAndTypes() {
        val original = schema()
        assertEquals(original, MediaModelSchema.fromJson(original.toJson()))
        val imageOnly = original.copy(models = original.models.filter { it.kind == "image" }, variants = emptyList())
        assertEquals(imageOnly, MediaModelSchema.fromJson(imageOnly.toJson()))
    }

    @Test fun findUserHandlesProfileAndMinimalUserWithDarkAvatarField() {
        val profile = object {
            override fun toString() = "ProfileUser(id=123456, screenName=alice_x, name=Alice, verifiedType=null, profileImageUrl=https://pbs.twimg.com/profile_images/1/a_normal.jpg, profileImageDarkUrl=https://pbs.twimg.com/profile_images/1/a_dark.jpg, isProtected=false)"
        }
        val minimal = object {
            override fun toString() = "MinimalUser(id=7890, screenName=bob_x, name=Bob, profileImageUrl=https://pbs.twimg.com/profile_images/2/b_normal.jpg, profileImageDarkUrl=null, verifiedType=null)"
        }
        val u1 = HostMediaSelection.findUser(profile)!!
        assertEquals("123456", u1.id)
        assertEquals("alice_x", u1.handle)
        assertEquals("Alice", u1.name)
        assertEquals("https://pbs.twimg.com/profile_images/1/a_normal.jpg", u1.avatar)

        val u2 = HostMediaSelection.findUser(minimal)!!
        assertEquals("7890", u2.id)
        assertEquals("bob_x", u2.handle)
        assertEquals("Bob", u2.name)
        assertEquals("https://pbs.twimg.com/profile_images/2/b_normal.jpg", u2.avatar)
    }

    @Test fun findUserSurvivesLargeMediaGalleryComponentAndMatchesQuotedPost() {
        val quoter = com.x.media.FakeUser("111", "quoter_user", "Quoter")
        val targetAuthor = com.x.media.FakeUser("222", "lxsxiaoling", "最深的幻想")
        val targetPhoto = Image("2135402001290997760", "https://pbs.twimg.com/media/Target.jpg")
        val targetMedia = HostMediaSelection.fromModel(targetPhoto, schema())!!

        val quotedPost = com.x.media.FakeContextualPost(
            com.x.media.FakeCanonicalPost("2135402001290997760", listOf(targetPhoto), targetAuthor),
        )
        val contextual = com.x.media.FakeContextualPost(
            com.x.media.FakeCanonicalPost("2135402009999999999", emptyList(), quoter),
            quotedPost = quotedPost,
        )
        val component = com.x.media.FakeGalleryComponent(
            depA = com.x.media.buildHeavyDiTree(5),
            depB = com.x.media.buildHeavyDiTree(5),
            depC = com.x.media.buildHeavyDiTree(5),
            stateFlow = kotlinx.coroutines.flow.FakeStateFlow(com.x.media.FakeGalleryState(contextual)),
        )
        val innerCallback: (Any?) -> Unit = { component.hashCode() }
        val saveCallback: () -> Unit = { innerCallback(targetPhoto) }

        val found = HostMediaSelection.findUser(saveCallback, targetPhoto, targetMedia)
        assertNotNull("Expected author from MediaGalleryComponent StateFlow despite heavy DI fields", found)
        assertEquals("222", found!!.id)
        assertEquals("lxsxiaoling", found.handle)
        assertEquals("最深的幻想", found.name)
    }

    @Test fun findUserSurvivesLargeVideoTabComponentAndMatchesActiveOrFeedVideo() {
        val firstAuthor = com.x.media.FakeUser("111", "first_user", "First")
        val activeAuthor = com.x.media.FakeUser("222", "kotomi0km", "空明kotomi")
        val video1 = Video("1001", null, listOf(VariantModel("video/mp4", 1000, "https://video.twimg.com/1.mp4")), "9001")
        val video2 = Video("2002", null, listOf(VariantModel("video/mp4", 1000, "https://video.twimg.com/2.mp4")), "9002")
        val media2 = HostMediaSelection.fromModel(video2, schema())!!

        val post1 = com.x.media.FakeContextualPost(com.x.media.FakeCanonicalPost("9001", listOf(video1), firstAuthor))
        val post2 = com.x.media.FakeContextualPost(com.x.media.FakeCanonicalPost("9002", listOf(video2), activeAuthor))

        // Active ProgressEvent path
        val withActive = com.x.media.FakeVideoTabComponent(
            depA = com.x.media.buildHeavyDiTree(5),
            depB = com.x.media.buildHeavyDiTree(5),
            depC = com.x.media.buildHeavyDiTree(5),
            active = com.x.media.FakeProgressEvent(post2),
            feedFlow = kotlinx.coroutines.flow.FakeStateFlow(listOf(post1, post2)),
        )
        val cb1: (Any?) -> Unit = { withActive.hashCode() }
        assertEquals("kotomi0km", HostMediaSelection.findUser(cb1, video2, media2)?.handle)

        // Feed list fallback path when active ProgressEvent is null (must match index 1, not index 0)
        val feedOnly = com.x.media.FakeVideoTabComponent(
            depA = com.x.media.buildHeavyDiTree(5),
            depB = com.x.media.buildHeavyDiTree(5),
            depC = com.x.media.buildHeavyDiTree(5),
            active = null,
            feedFlow = kotlinx.coroutines.flow.FakeStateFlow(listOf(post1, post2)),
        )
        val cb2: (Any?) -> Unit = { feedOnly.hashCode() }
        assertEquals("kotomi0km", HostMediaSelection.findUser(cb2, video2, media2)?.handle)
    }

    @Test fun findUserDoesNotMisattributeFromMultiItemFeedWhenMediaDoesNotMatch() {
        val authorA = com.x.media.FakeUser("111", "alice_x", "Alice")
        val authorB = com.x.media.FakeUser("222", "bob_x", "Bob")
        val photoA = Image("1001", "https://pbs.twimg.com/media/A.jpg")
        val photoB = Image("1002", "https://pbs.twimg.com/media/B.jpg")
        val unrelatedPhoto = Image("9999", "https://pbs.twimg.com/media/C.jpg")
        val unrelatedMedia = HostMediaSelection.fromModel(unrelatedPhoto, schema())!!

        val feed = listOf(
            com.x.media.FakeCanonicalPost("1001", listOf(photoA), authorA),
            com.x.media.FakeCanonicalPost("1002", listOf(photoB), authorB),
        )
        assertNull(HostMediaSelection.findUser(feed, unrelatedPhoto, unrelatedMedia))
    }

    @Test fun findPostContextReturnsAllMediaOfMatchedPostOnly() {
        val quoter = com.x.media.FakeUser("111", "quoter_user", "Quoter")
        val targetAuthor = com.x.media.FakeUser("222", "syunol_", "Syunol")
        val outerPhoto = Image("9000", "https://pbs.twimg.com/media/Outer.jpg")
        val photo1 = Image("2001", "https://pbs.twimg.com/media/One.jpg")
        val photo2 = Image("2002", "https://pbs.twimg.com/media/Two.png")
        val video3 = Video("2003", null, listOf(VariantModel("video/mp4", 2000, "https://video.twimg.com/three.mp4")), "8888")
        val media2 = HostMediaSelection.fromModel(photo2, schema())!!

        val quotedPost = com.x.media.FakeContextualPost(
            com.x.media.FakeCanonicalPost("8888", listOf(photo1, photo2, video3), targetAuthor),
        )
        val contextual = com.x.media.FakeContextualPost(
            com.x.media.FakeCanonicalPost("9999", listOf(outerPhoto), quoter),
            quotedPost = quotedPost,
        )
        val component = com.x.media.FakeGalleryComponent(
            depA = com.x.media.buildHeavyDiTree(4),
            depB = com.x.media.buildHeavyDiTree(4),
            depC = com.x.media.buildHeavyDiTree(4),
            stateFlow = kotlinx.coroutines.flow.FakeStateFlow(com.x.media.FakeGalleryState(contextual)),
        )
        val innerCallback: (Any?) -> Unit = { component.hashCode() }
        val saveCallback: () -> Unit = { innerCallback(photo2) }

        val ctx = HostMediaSelection.findPostContext(saveCallback, photo2, media2, schema())
        assertEquals("syunol_", ctx.user?.handle)
        assertEquals(listOf("2001", "2002", "2003"), ctx.items.map { it.mediaId })
        assertEquals(listOf("image", "image", "video"), ctx.items.map { it.type })
    }

    @Test fun findVideoRowMediaIdPrefersOwningCanonicalPostPlayableMediaOverMixedPhotoOrQuotedVideo() {
        val author = com.x.media.FakeUser("1534960200116908032", "kotomi0km", "空明kotomi")
        val photo = Image("2135276735294000001", "https://pbs.twimg.com/media/Photo.jpg")
        val ownVideo = Video("2135276735294062592", photo, listOf(VariantModel("video/mp4", 2000, "https://video.twimg.com/v.mp4")), "2135276735294062592")
        val quotedVideo = Video("2199999999999999999", null, listOf(VariantModel("video/mp4", 2000, "https://video.twimg.com/q.mp4")), "2199999999999999999")

        val quotedContextual = com.x.media.FakeContextualPost(
            com.x.media.FakeCanonicalPost("2199999999999999999", listOf(quotedVideo), author),
        )
        val outerContextual = com.x.media.FakeContextualPost(
            com.x.media.FakeCanonicalPost("2135276735294062592", listOf(photo, ownVideo), author),
            quotedPost = quotedContextual,
        )
        val presenter = com.x.media.FakeProfileVideoRowPresenter(
            depA = com.x.media.buildHeavyDiTree(3),
            contextualPost = outerContextual,
            depB = com.x.media.buildHeavyDiTree(3),
        )
        val onClick = com.x.media.FakeOnClickCapture(presenter)
        val rowData = com.x.media.FakeVideoRowData(
            postId = com.x.media.FakePostIdentifier("2135276735294062592"),
            text = "cosplay clip, thumbnailUrl=https://pbs.twimg.com/ext_tw_video_thumb/999999/pu/img/fake.jpg",
            mediaEntities = listOf(
                com.x.media.FakeMediaEntity("2135276735294000001"),
                com.x.media.FakeMediaEntity("2135276735294062592"),
            ),
            thumbnailUrl = "https://pbs.twimg.com/media/CustomPoster.jpg",
        )

        assertEquals("2135276735294062592", HostMediaSelection.findVideoRowMediaId(rowData, onClick, schema()))
    }

    @Test fun findVideoRowMediaIdHandlesGifAndThumbnailOrSingleEntityFallbacksWithoutGuessingMixedEntities() {
        val author = com.x.media.FakeUser("1534960200116908032", "kotomi0km", "空明kotomi")
        val gif = Gif("2130288201638326272", listOf(VariantModel("video/mp4", null, "https://video.twimg.com/g.mp4")))
        val presenter = com.x.media.FakeProfileVideoRowPresenter(
            depA = Any(),
            contextualPost = com.x.media.FakeContextualPost(
                com.x.media.FakeCanonicalPost("2130288201638326272", listOf(gif), author),
            ),
            depB = Any(),
        )
        val gifRow = com.x.media.FakeVideoRowData(
            postId = com.x.media.FakePostIdentifier("2130288201638326272"),
            text = "gif",
            mediaEntities = emptyList(),
            thumbnailUrl = "https://pbs.twimg.com/tweet_video_thumb/AbCdEf.jpg",
        )
        assertEquals("2130288201638326272", HostMediaSelection.findVideoRowMediaId(gifRow, com.x.media.FakeOnClickCapture(presenter), schema()))

        // Thumbnail URL fallback (ext_tw_video_thumb and amplify_video_thumb)
        assertEquals(
            "2126688304192278528",
            HostMediaSelection.extractVideoMediaIdFromThumbnailUrl("https://pbs.twimg.com/ext_tw_video_thumb/2126688304192278528/pu/img/xyz.jpg?name=small"),
        )
        assertEquals(
            "2135276735294062592",
            HostMediaSelection.extractVideoMediaIdFromThumbnailUrl("https://pbs.twimg.com/amplify_video_thumb/2135276735294062592/img/abc.jpg"),
        )
        assertNull(HostMediaSelection.extractVideoMediaIdFromThumbnailUrl("https://pbs.twimg.com/tweet_video_thumb/AbCdEf.jpg"))

        val thumbFallbackRow = com.x.media.FakeVideoRowData(
            postId = com.x.media.FakePostIdentifier("2126688304192278528"),
            text = "video",
            mediaEntities = listOf(com.x.media.FakeMediaEntity("111"), com.x.media.FakeMediaEntity("2126688304192278528")),
            thumbnailUrl = "https://pbs.twimg.com/ext_tw_video_thumb/2126688304192278528/pu/img/xyz.jpg",
        )
        assertEquals("2126688304192278528", HostMediaSelection.findVideoRowMediaId(thumbFallbackRow, null, schema()))

        // Single MediaEntity fallback when thumbnail is a custom pbs.twimg.com/media URL
        val singleEntityRow = com.x.media.FakeVideoRowData(
            postId = com.x.media.FakePostIdentifier("2135276735294062592"),
            text = "custom poster",
            mediaEntities = listOf(com.x.media.FakeMediaEntity("2135276735294062592")),
            thumbnailUrl = "https://pbs.twimg.com/media/CustomPoster.jpg",
        )
        assertEquals("2135276735294062592", HostMediaSelection.findVideoRowMediaId(singleEntityRow, null, schema()))

        // Ambiguous multi-entity post with custom poster and no presenter fails closed
        val ambiguousRow = com.x.media.FakeVideoRowData(
            postId = com.x.media.FakePostIdentifier("2135276735294062592"),
            text = "mixed",
            mediaEntities = listOf(com.x.media.FakeMediaEntity("111"), com.x.media.FakeMediaEntity("222")),
            thumbnailUrl = "https://pbs.twimg.com/media/CustomPoster.jpg",
        )
        assertNull(HostMediaSelection.findVideoRowMediaId(ambiguousRow, null, schema()))
    }

    private fun schema(): MediaModelSchema = MediaModelSchema(
        listOf(spec(Image::class.java, "image", "MediaContentImage("), spec(Video::class.java, "video", "MediaContentVideo("),
            spec(Gif::class.java, "gif", "MediaContentGif(")), listOf(spec(VariantModel::class.java, "variant", "MediaVariant(")))

    private fun spec(type: Class<*>, kind: String, prefix: String) = MediaModelClass(type.name, kind, prefix,
        type.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }.reversed().map {
            MediaModelField(type.name, it.name, it.type.name)
        })

    private open class Image(private val zz: String, private val aa: String, private val xy: String? = null) {
        override fun toString() = "MediaContentImage(mediaId=$zz, imageUrl=$aa, altText=$xy)"
    }
    private class LegacyImage(id: String, url: String) : Image(id, url)
    private class VariantModel(private val aa: String, private val zz: Int?, private val yy: String) {
        override fun toString() = "MediaVariant(url=$yy, bitRate=$zz, contentType=$aa)"
    }
    private class Video(private val qq: String, private val aa: Image?, private val zz: List<Any>, private val ss: String? = null) {
        override fun toString() = "MediaContentVideo(mediaId=$qq, previewImage=$aa, variants=$zz, sourcePostIdentifier=$ss)"
    }
    private class Gif(private val cc: String, private val bb: List<Any>) {
        override fun toString() = "MediaContentGif(mediaId=$cc, variants=$bb)"
    }
    private class Capture(private val first: Any?, private val second: Any? = null) : () -> Any? {
        override fun invoke() = first
    }
}
