package io.github.xblocker.hook

import org.junit.Assert.*
import org.junit.Test

class MediaMenuTargetsTest {
    private fun schema() = MediaModelSchema(listOf(MediaModelClass("host.Image", "image", "MediaContentImage(",
        listOf(MediaModelField("host.Image", "url", "java.lang.String")))), emptyList())
    private fun videoSchema() = MediaModelSchema(listOf(MediaModelClass("host.Video", "video", "MediaContentVideo(",
        listOf(MediaModelField("host.Video", "url", "java.lang.String")))), listOf(MediaModelClass("host.Variant",
        "variant", "MediaVariant(", listOf(MediaModelField("host.Variant", "url", "java.lang.String")))))
    private fun targets() = MediaMenuTargets(schema(), listOf("Lhost/Menu;->a()V"), null, null, "Lhost/Sheet;->b()V",
        "Lhost/Item;-><init>()V", "Lhost/Item;->id:Ljava/lang/Object;", "Lhost/List;->convert()V", null, null, null,
        listOf("Lhost/Dropdown;->row()V"), "Lhost/Icons;->download:Lhost/Icon;")
    private fun videoTargets() = targets().copy(models = videoSchema(), videoMenus = emptyList(), sheetRender = null,
        videoTrays = listOf("Lhost/Tray;->c()V"), videoRows = listOf("Lhost/Rows;->d()V"))
    @Test fun cachedTargetsKeepLegacyRoutesAndNativeIcon() {
        assertEquals(targets(), MediaMenuTargets.fromJson(targets().toJson()))
    }
    @Test fun cachedTargetsKeepImmersiveTrayRoutes() {
        assertEquals(videoTargets(), MediaMenuTargets.fromJson(videoTargets().toJson()))
    }
    @Test fun partialImageSchemaDoesNotClaimVideoSupport() {
        val capabilities = targets().capabilities()
        assertEquals(false, capabilities["videoMenus"])
        assertEquals(true, capabilities["photoMenus"])
        assertEquals(false, targets().copy(legacyRows = emptyList()).capabilities()["photoMenus"])
    }
    @Test fun profileTargetsKeepTrailingButtonAndMenuRoutes() {
        val profile = ProfileMediaTargets(listOf("Lhost/Row;->e()V"), "host.Button",
            "Lhost/Button;-><init>()V", "Lhost/Immutable;->p()V", "host.Operation", "name",
            "Lhost/Follow;->k()V", "Lhost/Render;->c()V", "Lhost/Empty;->a:Lhost/Empty;",
            "host.MenuItem", "Lhost/MenuItem;-><init>()V", "host.MenuModel", "Lhost/MenuRender;->j()V",
            "Lhost/Icons;->download:Lhost/Icon;", "mediaQueryId1234",
            "host.PostsOperation", "name", "postsQueryId5678")
        assertEquals(profile, ProfileMediaTargets.fromJson(profile.toJson()))
    }
    @Test fun immersiveTrayNeedsBothComposableAndRowList() {
        assertEquals(true, videoTargets().capabilities()["videoMenus"])
        assertEquals(false, videoTargets().copy(videoRows = emptyList()).capabilities()["videoMenus"])
        assertEquals(false, videoTargets().copy(videoTrays = emptyList()).capabilities()["videoMenus"])
    }
    @Test fun unifiedMediaViewerMenuRoundTripsAndEnablesPhotoAndVideoCapabilities() {
        val unified = targets().copy(
            models = MediaModelSchema(
                listOf(
                    MediaModelClass("host.Image", "image", "MediaContentImage(", listOf(MediaModelField("host.Image", "url", "java.lang.String"))),
                    MediaModelClass("host.Video", "video", "MediaContentVideo(", listOf(MediaModelField("host.Video", "url", "java.lang.String"))),
                ),
                listOf(MediaModelClass("host.Variant", "variant", "MediaVariant(", listOf(MediaModelField("host.Variant", "url", "java.lang.String")))),
            ),
            videoMenus = emptyList(),
            photoSheet = null,
            photoPopup = null,
            sheetRender = null,
            popupRow = null,
            legacyRows = emptyList(),
            mediaMenuEnum = "host.MenuOption",
            mediaOptions = "Lhost/Menu;->options(ZLhost/Media;)Lhost/List;",
            mediaPopup = "Lhost/Menu;->popup()V",
            mediaTray = "Lhost/Menu;->tray()V",
            mediaPopupRow = "Lhost/MenuRow;->a()V",
            mediaTrayRender = "Lhost/TrayRender;->a()V",
            mediaTrayActionCtor = "Lhost/TrayAction;-><init>()V",
            mediaCardRenderer = "Lhost/MediaCard;->f()V",
            drawWithContent = "Landroidx/compose/ui/draw/j;->f()V",
            drawContent = "Landroidx/compose/ui/node/k0;->a()V",
            mutableIntStateCtor = "Landroidx/compose/runtime/x1;-><init>(I)V",
        )
        assertEquals(unified, MediaMenuTargets.fromJson(unified.toJson()))
        val capabilities = unified.capabilities()
        assertEquals(true, capabilities["photoMenus"])
        assertEquals(true, capabilities["videoMenus"])
        assertEquals(true, capabilities["popupRow"])
        assertEquals(false, unified.copy(mediaMenuEnum = null).capabilities()["photoMenus"])
        assertEquals(false, unified.copy(mediaMenuEnum = null).capabilities()["videoMenus"])
    }
    @Test fun unifiedMediaViewerMenu1254SignaturesRoundTripAndSchemaVersionBumped() {
        val unified1254 = targets().copy(
            models = MediaModelSchema(
                listOf(
                    MediaModelClass("com.x.models.v4", "image", "MediaContentImage(", listOf(MediaModelField("com.x.models.v4", "b", "java.lang.String"))),
                    MediaModelClass("com.x.models.y4", "video", "MediaContentVideo(", listOf(MediaModelField("com.x.models.y4", "b", "java.lang.String"))),
                    MediaModelClass("com.x.models.s4", "gif", "MediaContentGif(", listOf(MediaModelField("com.x.models.s4", "b", "java.lang.String"))),
                ),
                listOf(MediaModelClass("com.x.models.media.e3", "variant", "MediaVariant(", listOf(MediaModelField("com.x.models.media.e3", "a", "java.lang.String")))),
            ),
            videoMenus = emptyList(),
            photoSheet = "Lcom/x/media/o5;->e(Ljava/util/List;Lkotlin/jvm/functions/Function1;Lkotlin/jvm/functions/Function0;Landroidx/compose/runtime/Composer;I)V",
            photoPopup = null,
            popupRow = null,
            legacyRows = emptyList(),
            mediaMenuEnum = "com.x.media.u1",
            mediaOptions = "Lcom/x/media/p0;->s(ZLcom/x/models/c5;Lcom/x/media/u1;)Lkotlinx/collections/immutable/d;",
            mediaPopup = "Lcom/x/media/p0;->f(ZLkotlin/jvm/functions/Function0;Lkotlin/jvm/functions/Function0;Lkotlin/jvm/functions/Function0;Lkotlin/jvm/functions/Function0;Lkotlin/jvm/functions/Function0;Lkotlinx/collections/immutable/d;Landroidx/compose/runtime/Composer;I)V",
            mediaTray = "Lcom/x/media/p0;->g(Lkotlin/jvm/functions/Function0;Lkotlin/jvm/functions/Function0;Lkotlin/jvm/functions/Function0;Lkotlin/jvm/functions/Function0;Lkotlin/jvm/functions/Function0;Lcom/x/media/o1;Lkotlinx/collections/immutable/d;Landroidx/compose/runtime/Composer;I)V",
            mediaPopupRow = "Lcom/x/ui/common/ports/menu/c;->a(Ljava/lang/String;Lkotlin/jvm/functions/Function0;Landroidx/compose/ui/Modifier;Lcom/x/icons/b;ZLandroidx/compose/ui/graphics/z;ZZZZLjava/lang/String;Lkotlin/jvm/functions/Function2;Landroidx/compose/runtime/Composer;III)V",
            mediaTrayRender = "Lcom/x/ui/immersive/chrome/v2;->a(Lkotlin/jvm/functions/Function0;Ljava/util/List;Lkotlin/jvm/functions/Function0;Landroidx/compose/ui/Modifier;Landroidx/compose/runtime/Composer;II)V",
            mediaTrayActionCtor = "Lcom/x/ui/immersive/chrome/o2;-><init>(Lcom/x/icons/b;Ljava/lang/String;Lkotlin/jvm/functions/Function0;)V",
            profileVideoRowRenderer = "Lcom/x/profile/timeline/v;->c(Lcom/x/profile/timeline/z;Lcom/x/models/text/j0;Lkotlin/jvm/functions/Function0;Landroidx/compose/ui/Modifier;Landroidx/compose/runtime/Composer;I)V",
            profileVideoThumbnailRenderer = "Lcom/x/profile/timeline/v;->b(Ljava/lang/String;Ljava/lang/String;Lcom/x/models/text/j0;Landroidx/compose/ui/Modifier;Landroidx/compose/runtime/Composer;I)V",
        )
        assertEquals(unified1254, MediaMenuTargets.fromJson(unified1254.toJson()))
        assertEquals(
            "Lcom/x/profile/timeline/v;->c(Lcom/x/profile/timeline/z;Lcom/x/models/text/j0;Lkotlin/jvm/functions/Function0;Landroidx/compose/ui/Modifier;Landroidx/compose/runtime/Composer;I)V",
            MediaMenuTargets.fromJson(unified1254.toJson()).profileVideoRowRenderer,
        )
        assertEquals(
            "Lcom/x/profile/timeline/v;->b(Ljava/lang/String;Ljava/lang/String;Lcom/x/models/text/j0;Landroidx/compose/ui/Modifier;Landroidx/compose/runtime/Composer;I)V",
            MediaMenuTargets.fromJson(unified1254.toJson()).profileVideoThumbnailRenderer,
        )
        assertTrue(unified1254.mediaMenuReady)
        assertTrue(unified1254.photoReady)
        assertTrue(unified1254.videoReady)
        val capabilities = unified1254.capabilities()
        assertEquals(true, capabilities["photoMenus"])
        assertEquals(true, capabilities["videoMenus"])
        assertEquals(true, capabilities["popupRow"])
        assertEquals(true, capabilities["sheetItems"])
        assertEquals(true, capabilities["sheetRender"])
        assertEquals(true, capabilities["mediaModels"])
        val schemaField = MediaMenuLocator::class.java.getDeclaredField("SCHEMA").apply { isAccessible = true }
        assertTrue("SCHEMA must be bumped past 17 to invalidate cached scans without profile video row targets", schemaField.getInt(null) >= 18)
    }
}
