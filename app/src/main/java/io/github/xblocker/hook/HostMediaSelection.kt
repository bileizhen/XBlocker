package io.github.xblocker.hook

import java.net.URI
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap

/** Selection is scoped to the viewer's current model, never the last observed network URL. */
internal object HostMediaSelection {
    data class Media(val url: String, val mediaId: String, val type: String, val tweetId: String)
    data class Variant(val url: String, val bitrate: Int?, val mime: String)
    data class User(val id: String, val handle: String, val name: String?, val avatar: String?)
    data class PostContext(val user: User?, val items: List<Media>)

    /**
     * The tweet author shown in the viewer, found in the same captured state as the media.
     * X's user models print as ProfileUser/MinimalUser/SerializableXUser(id=..., screenName=..., name=...).
     *
     * Uses prioritized BFS (not DFS) so large viewer components with dozens of injected services
     * (e.g. MediaGalleryComponent, VideoTabComponent) do not exhaust the budget before reaching
     * StateFlow/navigation/post fields. When [selected] or [media] is provided, prefers a post
     * object that directly owns that media (avoiding wrong-author attribution in feeds, threads,
     * reposts, and quote tweets).
     */
    fun findUser(root: Any?, selected: Any? = null, media: Media? = null): User? =
        findPostContext(root, selected, media, schema = null).user

    /**
     * Resolves both the owning tweet author and, when [schema] is provided, all downloadable media
     * items belonging to the exact post that owns [selected] (in post order, deduplicated by mediaId).
     */
    fun findPostContext(
        root: Any?,
        selected: Any? = null,
        media: Media? = null,
        schema: MediaModelSchema? = null,
    ): PostContext {
        val fallbackItems = listOfNotNull(media)
        root ?: return PostContext(null, fallbackItems)
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val highQueue = ArrayDeque<TraversalNode>()
        val normalQueue = ArrayDeque<TraversalNode>()
        val targetMediaId = media?.mediaId
        val targetTweetId = media?.tweetId?.takeIf { it != targetMediaId }
        val requireMatch = selected != null || media != null
        var fallbackSingleUser: User? = null
        var sawMultipleSingleUsers = false

        fun enqueue(value: Any, depth: Int, fromList: Boolean, highPriority: Boolean) {
            if (depth > 9) return
            if (selected != null && value === selected) return
            if (!seen.add(value)) return
            val node = TraversalNode(value, depth, fromList)
            if (highPriority) highQueue.addLast(node) else normalQueue.addLast(node)
        }

        enqueue(root, 0, fromList = false, highPriority = true)
        var budget = 2048
        while ((highQueue.isNotEmpty() || normalQueue.isNotEmpty()) && budget-- > 0) {
            val (value, depth, fromList) = if (highQueue.isNotEmpty()) highQueue.removeFirst() else normalQueue.removeFirst()
            if (value is Lazy<*>) continue
            parseUser(value)?.let { user ->
                if (!requireMatch) return PostContext(user, fallbackItems)
                if (!fromList) {
                    if (fallbackSingleUser == null) fallbackSingleUser = user
                    else if (fallbackSingleUser.id != user.id) sawMultipleSingleUsers = true
                }
                continue
            }
            if (isTerminalValue(value)) continue
            if (value is Iterable<*> || value.javaClass.isArray) {
                val items = if (value is Iterable<*>) value else (value as? Array<*>)?.asIterable()
                val list = items?.take(32)?.filterNotNull().orEmpty()
                val multi = fromList || list.size > 1
                for (child in list) enqueue(child, depth + 1, multi, highPriority = false)
                continue
            }
            val className = value.javaClass.name
            if (isUnwrappableHolder(className)) {
                val getter = runCatching { value.javaClass.getMethod("getValue") }.getOrNull()
                if (getter != null) {
                    val inner = runCatching { getter.invoke(value) }.getOrNull()
                    if (inner != null) enqueue(inner, depth, fromList, highPriority = true)
                } else {
                    for (child in nonStaticObjectFields(value)) {
                        if (isUnwrappableHolder(child.javaClass.name)) {
                            enqueue(child, depth, fromList, highPriority = true)
                        }
                    }
                }
                continue
            }
            if (value !== root && !isInspectable(value, className)) continue
            val fields = nonStaticObjectFields(value)
            if (requireMatch) {
                var directUser: User? = null
                var ambiguousUsers = false
                for (child in fields) {
                    val u = parseUser(child) ?: continue
                    if (directUser == null) directUser = u
                    else if (directUser.id != u.id) { ambiguousUsers = true; break }
                }
                if (directUser != null && !ambiguousUsers) {
                    val matched = matchSelectedMedia(value, fields, selected, targetMediaId, targetTweetId)
                    if (matched != null) {
                        val allMedia = if (schema != null && matched.siblingModels.isNotEmpty()) {
                            extractDownloadableMedia(matched.siblingModels, schema, fallbackItems)
                        } else fallbackItems
                        return PostContext(directUser, allMedia)
                    }
                }
            }
            for (child in fields) {
                if (child is Lazy<*> || isTerminalValue(child)) continue
                val childName = child.javaClass.name
                val high = !(child is Iterable<*> || child.javaClass.isArray) && isHighPriority(child, childName)
                enqueue(child, depth + 1, fromList, highPriority = high)
            }
        }
        val fallbackUser = if (!sawMultipleSingleUsers) fallbackSingleUser else null
        return PostContext(fallbackUser, fallbackItems)
    }

    private data class MatchedMedia(val siblingModels: List<Any>)

    private fun extractDownloadableMedia(
        models: List<Any>,
        schema: MediaModelSchema,
        fallback: List<Media>,
    ): List<Media> {
        val result = ArrayList<Media>(models.size)
        val seenIds = HashSet<String>(models.size)
        for (model in models) {
            val parsed = fromModel(model, schema) ?: continue
            if (seenIds.add(parsed.mediaId)) result += parsed
        }
        return if (result.isNotEmpty()) result else fallback
    }

    private data class TraversalNode(val value: Any, val depth: Int, val fromList: Boolean)

    private fun parseUser(value: Any): User? {
        if (isTerminalValue(value) || value is Iterable<*> || value.javaClass.isArray ||
            value is kotlin.Function<*> || value is Lazy<*>) return null
        if (isUnwrappableHolder(value.javaClass.name)) return null
        val text = runCatching { value.toString() }.getOrNull() ?: return null
        val prefix = USER_PREFIXES.firstOrNull { text.startsWith(it) } ?: return null
        val id = text.substringAfter(prefix, "")
            .substringBefore(", screenName=", "")
            .removePrefix("UserIdentifier(id=")
            .removeSuffix(")")
        if (!USER_ID.matches(id)) return null
        val handle = text.substringAfter(", screenName=", "").substringBefore(", name=", "").removePrefix("@")
        if (!HANDLE.matches(handle)) return null
        val name = text.substringAfter(", name=", "")
            .substringBefore(", verifiedType=")
            .substringBefore(", profileImageUrl=")
            .takeIf { it.isNotBlank() && it != "null" && it.length <= 128 && it.none(Char::isISOControl) }
        val avatar = text.substringAfter(", profileImageUrl=", "")
            .substringBefore(", ").substringBefore(")")
            .takeIf { it.startsWith("https://pbs.twimg.com/profile_images/") && it.length <= 512 }
        return User(id, handle, name, avatar)
    }

    private fun isTerminalValue(value: Any): Boolean = value is String || value is Number ||
        value is Boolean || value is Char || value is Enum<*> || value is Class<*> ||
        value is Map<*, *> || value is Throwable

    private fun isUnwrappableHolder(className: String): Boolean =
        className.startsWith("kotlinx.coroutines.flow.") ||
            className.startsWith("androidx.compose.runtime.") ||
            className.startsWith("com.arkivanov.decompose.value.")

    private fun isInspectable(value: Any, className: String): Boolean {
        if (className.startsWith("android.") || className.startsWith("androidx.") ||
            className.startsWith("java.") || className.startsWith("javax.") ||
            className.startsWith("kotlin.coroutines.") || className.startsWith("kotlinx.coroutines.") ||
            className.startsWith("okhttp3.") || className.startsWith("okio.")) return false
        return className.startsWith("com.x.") || className.startsWith("com.twitter.") ||
            className.startsWith("ai.x.") || value is kotlin.Function<*>
    }

    private fun isHighPriority(value: Any, className: String): Boolean =
        isUnwrappableHolder(className) || value is kotlin.Function<*> ||
            className.startsWith("com.x.models.") || className.startsWith("com.twitter.model.") ||
            className.startsWith("com.x.navigation.")

    private fun nonStaticObjectFields(value: Any): List<Any> {
        val result = ArrayList<Any>()
        var type: Class<*>? = value.javaClass
        repeat(5) {
            val owner = type ?: return@repeat
            if (owner == Any::class.java) return@repeat
            for (field in owner.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val child = runCatching { field.isAccessible = true; field.get(value) }.getOrNull() ?: continue
                result += child
            }
            type = owner.superclass
        }
        return result
    }

    private fun matchSelectedMedia(
        owner: Any,
        fields: List<Any>,
        selected: Any?,
        targetMediaId: String?,
        targetTweetId: String?,
    ): MatchedMedia? {
        for (field in fields) {
            if (isMatchingMediaObject(field, selected, targetMediaId)) return MatchedMedia(listOf(field))
            if (field is Iterable<*> || field.javaClass.isArray) {
                val items = if (field is Iterable<*>) field else (field as? Array<*>)?.asIterable()
                if (items != null) {
                    val collected = ArrayList<Any>()
                    var matched = false
                    var count = 0
                    for (item in items) {
                        if (count++ >= 16) break
                        if (item == null) continue
                        collected += item
                        if (!matched && isMatchingMediaObject(item, selected, targetMediaId)) matched = true
                    }
                    if (matched) return MatchedMedia(collected)
                }
            }
        }
        if (targetTweetId != null) {
            val hasIdField = fields.any { field ->
                !isTerminalValue(field) && !(field is Iterable<*>) && !field.javaClass.isArray &&
                    runCatching { field.toString() }.getOrNull() == targetTweetId
            }
            if (hasIdField) {
                val printed = runCatching { owner.toString() }.getOrNull()
                if (printed != null && (printed.startsWith("CanonicalPost(id=$targetTweetId,") ||
                        printed.startsWith("CanonicalPost(id=PostIdentifier(value=$targetTweetId)"))) {
                    return MatchedMedia(emptyList())
                }
            }
        }
        return null
    }

    private fun isMatchingMediaObject(candidate: Any, selected: Any?, targetMediaId: String?): Boolean {
        if (selected != null && (candidate === selected || runCatching { candidate == selected }.getOrDefault(false))) {
            return true
        }
        if (targetMediaId == null || isTerminalValue(candidate) || candidate is Iterable<*> ||
            candidate.javaClass.isArray || candidate is kotlin.Function<*> || candidate is Lazy<*>) return false
        var hasMatchingStringField = false
        var type: Class<*>? = candidate.javaClass
        repeat(3) {
            val owner = type ?: return@repeat
            if (owner == Any::class.java) return@repeat
            for (field in owner.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type != String::class.java) continue
                val value = runCatching { field.isAccessible = true; field.get(candidate) as? String }.getOrNull()
                if (value == targetMediaId) {
                    hasMatchingStringField = true
                    break
                }
            }
            if (hasMatchingStringField) return@repeat
            type = owner.superclass
        }
        if (!hasMatchingStringField) return false
        val text = runCatching { candidate.toString() }.getOrNull() ?: return false
        return text.startsWith("MediaContent") || text.contains("mediaId=$targetMediaId")
    }

    private val USER_PREFIXES = listOf("ProfileUser(id=", "MinimalUser(id=", "SerializableXUser(id=")
    private val USER_ID = Regex("\\d{1,32}")
    private val HANDLE = Regex("[A-Za-z0-9_]{1,15}")

    fun highestMp4(variants: List<Variant>): Variant? = variants.filter {
        it.mime.equals("video/mp4", true) && runCatching {
            val u = URI(it.url)
            u.scheme == "https" && u.host == "video.twimg.com" && u.path.endsWith(".mp4")
        }.getOrDefault(false)
    }.maxByOrNull { it.bitrate ?: 0 }

    fun originalPhoto(raw: String): String {
        val uri = URI(raw)
        require(uri.scheme == "https" && uri.host == "pbs.twimg.com" && uri.path.startsWith("/media/"))
        val extension = uri.path.substringAfterLast('.', "").substringBefore(':')
        val query = uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }
        val format = query.firstOrNull { it.startsWith("format=") }?.substringAfter('=')
            ?: extension.takeIf { it in setOf("jpg", "jpeg", "png", "webp", "gif") } ?: "jpg"
        require(format in setOf("jpg", "jpeg", "png", "webp", "gif"))
        val path = if (extension in setOf("jpg", "jpeg", "png", "webp", "gif")) uri.path.substringBeforeLast('.') else uri.path
        return "https://pbs.twimg.com$path?" + (query.filterNot {
            it.substringBefore('=') in setOf("format", "name")
        } + listOf("format=$format", "name=orig")).joinToString("&")
    }

    private val mediaIdFieldCache = ConcurrentHashMap<Class<*>, Field>()
    private val mediaKindCache = ConcurrentHashMap<Class<*>, String>()

    /**
     * Fast O(1) mediaId lookup for timeline/grid composables after resolving the proven mediaId
     * field once per host model class (MediaContentImage / MediaContentVideo / MediaContentGif).
     */
    fun mediaIdOf(model: Any?, schema: MediaModelSchema): String? = runCatching {
        model ?: return null
        val cls = model.javaClass
        mediaIdFieldCache[cls]?.let { field ->
            return (field.get(model) as? String)?.takeIf { mediaId.matches(it) }
        }
        val spec = specFor(model, schema.models) ?: return null
        if (mediaKindCache.size < 32) mediaKindCache[cls] = spec.kind
        val values = readValues(model, spec)
        val record = description(model, spec, values) ?: return null
        val expected = record["mediaId"]?.takeIf { mediaId.matches(it) } ?: return null
        val matchingFields = spec.fields.mapNotNull { candidate ->
            if (candidate.type != "java.lang.String") return@mapNotNull null
            val owner = generateSequence(cls as Class<*>?) { it.superclass }.take(8)
                .singleOrNull { it.name == candidate.owner } ?: return@mapNotNull null
            val field = runCatching { owner.getDeclaredField(candidate.name).apply { isAccessible = true } }.getOrNull()
                ?: return@mapNotNull null
            if (runCatching { field.get(model) as? String }.getOrNull() == expected) field else null
        }
        if (matchingFields.size == 1 && mediaIdFieldCache.size < 32) {
            mediaIdFieldCache[cls] = matchingFields[0]
            return expected
        }
        stringProperty(record, values, "mediaId")?.takeIf { mediaId.matches(it) }
    }.getOrNull()

    fun isVideoModel(model: Any?, schema: MediaModelSchema): Boolean = runCatching {
        model ?: return false
        val cls = model.javaClass
        mediaKindCache[cls]?.let { return it == "video" }
        val spec = specFor(model, schema.models) ?: return false
        if (mediaKindCache.size < 32) mediaKindCache[cls] = spec.kind
        spec.kind == "video"
    }.getOrDefault(false)

    fun isPlayableMediaModel(model: Any?, schema: MediaModelSchema): Boolean = runCatching {
        model ?: return false
        val cls = model.javaClass
        mediaKindCache[cls]?.let { return it == "video" || it == "gif" }
        val spec = specFor(model, schema.models) ?: return false
        if (mediaKindCache.size < 32) mediaKindCache[cls] = spec.kind
        spec.kind == "video" || spec.kind == "gif"
    }.getOrDefault(false)

    /**
     * Extracts a Twitter video mediaId directly from standard video thumbnail CDN URLs
     * (`ext_tw_video_thumb/<mediaId>/...` or `amplify_video_thumb/<mediaId>/...`).
     */
    fun extractVideoMediaIdFromThumbnailUrl(url: String?): String? {
        if (url.isNullOrEmpty()) return null
        return VIDEO_THUMB_MEDIA_ID.find(url)?.groupValues?.getOrNull(1)?.takeIf { mediaId.matches(it) }
    }

    /**
     * Resolves the rendered video's mediaId for X's Profile → Videos tab horizontal row.
     *
     * Resolution order:
     * 1. Exact playable [MediaContentVideo]/[MediaContentGif] from the row's [onClick] callback
     *    (which captures the row presenter and owning CanonicalPost, matching [VideoRowData]'s
     *    postId so mixed-media posts and quote tweets resolve to the exact rendered video).
     * 2. Video thumbnail CDN URL on [rowData] (`ext_tw_video_thumb`/`amplify_video_thumb`).
     * 3. Unambiguous single `MediaEntity(id=...)` in [rowData]'s media-entities list.
     */
    fun findVideoRowMediaId(rowData: Any?, onClick: Any?, schema: MediaModelSchema): String? = runCatching {
        val expectedPostId = extractVideoRowPostId(rowData)
        findPlayableMediaIdInCallback(onClick, expectedPostId, schema)?.let { return it }
        extractVideoMediaIdFromRowData(rowData)
    }.getOrNull()

    private fun extractVideoRowPostId(rowData: Any?): String? {
        rowData ?: return null
        val text = runCatching { rowData.toString() }.getOrNull() ?: return null
        if (!text.startsWith("VideoRowData(postId=")) return null
        val raw = text.substringAfter("VideoRowData(postId=").substringBefore(", text=")
        val id = raw.removePrefix("PostIdentifier(value=").removeSuffix(")")
        return id.takeIf { USER_ID.matches(it) }
    }

    private fun findPlayableMediaIdInCallback(
        onClick: Any?,
        expectedPostId: String?,
        schema: MediaModelSchema,
    ): String? {
        onClick ?: return null
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val highQueue = ArrayDeque<Pair<Any, Int>>()
        val normalQueue = ArrayDeque<Pair<Any, Int>>()
        var fallbackPlayableId: String? = null

        fun enqueue(value: Any, depth: Int, highPriority: Boolean) {
            if (depth > 5) return
            if (!seen.add(value)) return
            val node = value to depth
            if (highPriority) highQueue.addLast(node) else normalQueue.addLast(node)
        }

        enqueue(onClick, 0, highPriority = true)
        var budget = 256
        while ((highQueue.isNotEmpty() || normalQueue.isNotEmpty()) && budget-- > 0) {
            val (value, depth) = if (highQueue.isNotEmpty()) highQueue.removeFirst() else normalQueue.removeFirst()
            if (value is Lazy<*> || isTerminalValue(value)) continue
            if (isPlayableMediaModel(value, schema)) {
                mediaIdOf(value, schema)?.let { return it }
                continue
            }
            if (specFor(value, schema.models) != null) continue
            if (value is Iterable<*> || value.javaClass.isArray) continue
            val className = value.javaClass.name
            if (isUnwrappableHolder(className)) {
                val getter = runCatching { value.javaClass.getMethod("getValue") }.getOrNull()
                val inner = if (getter != null) runCatching { getter.invoke(value) }.getOrNull() else null
                if (inner != null) enqueue(inner, depth, highPriority = true)
                continue
            }
            if (value !== onClick && !isInspectable(value, className)) continue
            val fields = nonStaticObjectFields(value)
            var foundMediaList = false
            var firstPlayableId: String? = null
            for (field in fields) {
                if (field !is Iterable<*> && !field.javaClass.isArray) continue
                val items = if (field is Iterable<*>) field else (field as? Array<*>)?.asIterable() ?: continue
                var count = 0
                for (item in items) {
                    if (count++ >= 16) break
                    if (item == null) continue
                    if (specFor(item, schema.models) != null) {
                        foundMediaList = true
                        if (firstPlayableId == null && isPlayableMediaModel(item, schema)) {
                            firstPlayableId = mediaIdOf(item, schema)
                        }
                    }
                }
                if (firstPlayableId != null) break
            }
            if (foundMediaList) {
                val id = firstPlayableId
                if (id != null) {
                    if (expectedPostId == null) return id
                    val printed = runCatching { value.toString() }.getOrNull()
                    if (printed != null && (printed.startsWith("CanonicalPost(id=$expectedPostId,") ||
                            printed.startsWith("CanonicalPost(id=PostIdentifier(value=$expectedPostId)"))) {
                        return id
                    }
                    if (printed == null || !printed.startsWith("CanonicalPost(id=")) {
                        if (fallbackPlayableId == null) fallbackPlayableId = id
                    }
                }
                // Do not descend from one post's media/sub-fields into nested unrelated graphs unless
                // expectedPostId is still unresolved (e.g. wrapper holding CanonicalPost).
            }
            for (child in fields) {
                if (child is Lazy<*> || isTerminalValue(child) || child is Iterable<*> || child.javaClass.isArray) continue
                val childName = child.javaClass.name
                val high = isHighPriority(child, childName) || childName.startsWith("com.x.profile.")
                enqueue(child, depth + 1, highPriority = high)
            }
        }
        return fallbackPlayableId
    }

    private fun extractVideoMediaIdFromRowData(rowData: Any?): String? {
        rowData ?: return null
        val fields = nonStaticObjectFields(rowData)
        // Prefer video thumbnail URL first (disambiguates mixed photo+video posts).
        for (field in fields) {
            if (field is String) {
                extractVideoMediaIdFromThumbnailUrl(field)?.let { return it }
            }
        }
        // Fallback: unambiguous single MediaEntity(id=...) entry on VideoRowData.mediaEntities.
        val entityIds = LinkedHashSet<String>()
        for (field in fields) {
            if (field !is Iterable<*> && !field.javaClass.isArray) continue
            val items = if (field is Iterable<*>) field else (field as? Array<*>)?.asIterable() ?: continue
            var count = 0
            for (item in items) {
                if (count++ >= 16) break
                val text = runCatching { item?.toString() }.getOrNull() ?: continue
                if (!text.startsWith("MediaEntity(id=")) continue
                val id = text.substringAfter("MediaEntity(id=").substringBefore(", ")
                if (mediaId.matches(id)) entityIds += id
            }
        }
        return entityIds.singleOrNull()
    }

    /** X's own Download Video row is gated on this model flag; null means the model does not expose it. */
    fun isDownloadable(model: Any?, schema: MediaModelSchema): Boolean? = runCatching {
        model ?: return null
        val spec = specFor(model, schema.models) ?: return null
        val values = readValues(model, spec)
        val record = description(model, spec, values) ?: return null
        record["isDownloadable"]?.toBooleanStrictOrNull()
    }.getOrNull()

    fun fromModel(model: Any?, schema: MediaModelSchema): Media? = runCatching {
        model ?: return null
        val spec = specFor(model, schema.models) ?: return null
        val values = readValues(model, spec)
        val record = description(model, spec, values) ?: return null
        val id = stringProperty(record, values, "mediaId")?.takeIf { mediaId.matches(it) } ?: return null
        if (spec.kind == "image") {
            val url = stringProperty(record, values, "imageUrl") ?: return null
            return Media(originalPhoto(url), id, "image", id)
        }
        if (spec.kind !in setOf("video", "gif")) return null
        val printedVariants = record["variants"] ?: return null
        val lists = values.filterIsInstance<Iterable<*>>().filter { it.toString() == printedVariants }
        val variants = lists.singleOrNull()?.toList()?.takeIf { it.size in 1..64 } ?: return null
        // A video without MP4 must not fall through to its preview image.
        val best = highestMp4(variants.mapNotNull { readVariant(it, schema) }) ?: return null
        val post = record["sourcePostIdentifier"]?.takeIf { raw ->
            raw.toLongOrNull()?.let { it > 0 } == true && values.count { it?.toString() == raw } == 1
        }
        Media(best.url, id, "video", post ?: id)
    }.getOrNull()

    /**
     * Follow captures/controller fields only, never media collections or a model's preview. Multiple
     * selected candidates are ambiguous and deliberately disable the action instead of saving the
     * first/last media observed. All objects are visited by identity and the graph budget is small.
     */
    fun findInCallback(callback: Any, schema: MediaModelSchema): Any? {
        val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        val selected = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        var exhausted = false
        fun visit(value: Any, depth: Int) {
            if (!seen.add(value)) return
            if (seen.size > 64) { exhausted = true; return }
            if (specFor(value, schema.models) != null) { selected += value; return }
            if (depth >= 4 || value is Iterable<*> || value is Map<*, *> || value.javaClass.isArray) return
            val name = value.javaClass.name
            if (!hostObject(name) && !(value === callback && value is kotlin.Function<*>)) return
            // Unsupported media/model data is a leaf too: do not descend into its preview image.
            if (name.startsWith("com.x.models.") || name.startsWith("com.twitter.model.")) return
            var type: Class<*>? = value.javaClass
            var visitedFields = 0
            val children = mutableListOf<Any>()
            repeat(6) {
                val owner = type ?: return@repeat
                if (owner != value.javaClass && !hostObject(owner.name)) return@repeat
                for (f in owner.declaredFields) {
                    if (Modifier.isStatic(f.modifiers) || f.type.isPrimitive) continue
                    if (++visitedFields > 128) { exhausted = true; return }
                    val child = runCatching { f.isAccessible = true; f.get(value) }.getOrNull() ?: continue
                    if (child is Iterable<*> || child is Map<*, *> || child.javaClass.isArray) continue
                    children += child
                }
                type = owner.superclass
            }
            val direct = children.filter { specFor(it, schema.models) != null }
            if (direct.isNotEmpty()) {
                direct.forEach { selected += it }
                return
            }
            children.filter { hostObject(it.javaClass.name) }.forEach { visit(it, depth + 1) }
        }
        visit(callback, 0)
        return selected.singleOrNull()?.takeUnless { exhausted }
    }

    private fun hostObject(name: String) = name.startsWith("com.x.") || name.startsWith("com.twitter.")

    private fun readVariant(value: Any?, schema: MediaModelSchema): Variant? = runCatching {
        value ?: return null
        val spec = specFor(value, schema.variants) ?: return null
        val fields = readValues(value, spec)
        val record = description(value, spec, fields) ?: return null
        val url = stringProperty(record, fields, "url") ?: return null
        val mime = stringProperty(record, fields, "contentType") ?: return null
        val rawRate = record["bitRate"] ?: return null
        val rates = fields.filter { it == null || it is Int }.filter { (it?.toString() ?: "null") == rawRate }
        if (rates.size != 1) return null
        val rate: Int? = if (rawRate == "null") null else {
            rawRate.toIntOrNull()?.takeIf { it >= 0 } ?: return null
        }
        Variant(url, rate, mime)
    }.getOrNull()

    private fun specFor(value: Any, models: List<MediaModelClass>): MediaModelClass? {
        // Named legacy subclasses may inherit the proven model's toString/fields.
        val hierarchy = generateSequence(value.javaClass as Class<*>?) { it.superclass }.take(8).map { it.name }.toSet()
        return models.filter { it.className in hierarchy }.singleOrNull()
    }

    private fun readValues(value: Any, spec: MediaModelClass): List<Any?> = spec.fields.map { candidate ->
        val owner = generateSequence(value.javaClass as Class<*>?) { it.superclass }.take(8)
            .single { it.name == candidate.owner }
        owner.getDeclaredField(candidate.name).apply {
            check(!Modifier.isStatic(modifiers) && type.name == candidate.type)
            isAccessible = true
        }.get(value)
    }

    private fun stringProperty(record: Map<String, String>, values: List<Any?>, key: String): String? {
        val expected = record[key] ?: return null
        return values.filterIsInstance<String>().filter { it == expected }.singleOrNull()
    }

    private fun description(value: Any, spec: MediaModelClass, fields: List<Any?>): Map<String, String>? {
        val text = value.toString()
        if (text.length !in (spec.toStringPrefix.length + 2)..65536 || !text.startsWith(spec.toStringPrefix) || !text.endsWith(')')) return null
        val printed = fields.map { it?.toString() ?: "null" }.distinct()
        if (printed.any { it.length > 65536 }) return null
        val result = linkedMapOf<String, String>()
        var start = spec.toStringPrefix.length
        while (start < text.lastIndex && result.size < 80) {
            val equal = text.indexOf('=', start)
            if (equal < start) return null
            val key = text.substring(start, equal)
            if (!propertyName.matches(key) || result.containsKey(key)) return null
            val valueStart = equal + 1
            // Match an entire proven field value before reading the next separator. User-controlled
            // alt text may legitimately contain commas, nested model-like text or unmatched brackets.
            val matches = printed.filter { raw ->
                text.regionMatches(valueStart, raw, 0, raw.length) && (valueStart + raw.length == text.lastIndex ||
                    text.startsWith(", ", valueStart + raw.length))
            }
            val raw = matches.singleOrNull() ?: return null
            result[key] = raw
            val end = valueStart + raw.length
            if (end == text.lastIndex) return result
            start = end + 2
        }
        return null
    }

    private val mediaId = Regex("[A-Za-z0-9_-]{1,128}")
    private val propertyName = Regex("[A-Za-z][A-Za-z0-9_]*")
    private val VIDEO_THUMB_MEDIA_ID = Regex("^https://pbs\\.twimg\\.com/(?:ext_tw_video_thumb|amplify_video_thumb)/(\\d{1,32})/")
}
