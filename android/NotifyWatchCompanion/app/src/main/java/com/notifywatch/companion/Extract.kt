package com.notifywatch.companion

import android.app.Notification
import android.app.Person
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.service.notification.StatusBarNotification
import android.util.Log
import android.util.Size
import java.io.ByteArrayOutputStream

/** What we keep about one notification on the phone. */
class Entry(
    val id: Int,
    val key: String,
    val pkg: String,
    val app: Int,
    val appName: String,
    val title: String,
    val text: String,
    val isGroup: Boolean,
    val reply: Notification.Action?,
    val imageUri: Uri?,
    val pictureBitmap: Bitmap?,
    val pictureIcon: Icon?,
    val time: Long,
    val videoUri: Uri? = null,
    val isVideo: Boolean = false,
) {
    val hasImage get() = imageUri != null || videoUri != null || pictureBitmap != null || pictureIcon != null
    /** Changes when the notification gets another picture (WhatsApp adds it a moment after the text). */
    val imageKey: String get() = "${imageUri ?: ""}|${videoUri ?: ""}|${pictureBitmap?.generationId ?: 0}|${pictureIcon?.hashCode() ?: 0}"
    @Volatile var jpeg: ByteArray? = null      // the picture, made small for the watch (filled when asked)
    @Volatile var jpegMax = 0                  // the size limit it was made for (maxW * 10000 + maxH)
    @Volatile var imageW = 0
    @Volatile var imageH = 0
}

object Extract {
    val WHATSAPP = setOf("com.whatsapp", "com.whatsapp.w4b")
    val MESSENGER = setOf("com.facebook.orca", "com.facebook.mlite")

    fun appCode(pkg: String) = when (pkg) {
        "com.whatsapp" -> Proto.APP_WHATSAPP
        "com.whatsapp.w4b" -> Proto.APP_WA_BUSINESS
        in MESSENGER -> Proto.APP_MESSENGER
        else -> Proto.APP_OTHER
    }

    private fun cs(b: Bundle, key: String): String? = b.getCharSequence(key)?.toString()?.takeIf { it.isNotBlank() }

    /** Returns null for notifications that should not go to the watch. */
    fun from(ctx: Context, sbn: StatusBarNotification, id: Int, myName: String): Entry? {
        val n = sbn.notification
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null      // WhatsApp "5 messages from 2 chats"
        if (n.flags and Notification.FLAG_ONGOING_EVENT != 0) return null      // "Checking for new messages", calls
        if (n.flags and Notification.FLAG_FOREGROUND_SERVICE != 0) return null
        val ex = n.extras ?: return null

        val convTitle = cs(ex, Notification.EXTRA_CONVERSATION_TITLE)
        val plainTitle = cs(ex, Notification.EXTRA_TITLE_BIG) ?: cs(ex, Notification.EXTRA_TITLE)
        val isGroup = if (Build.VERSION.SDK_INT >= 28) ex.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, convTitle != null) else convTitle != null
        val title = convTitle ?: plainTitle ?: appLabel(ctx, sbn.packageName)

        // Full text: MessagingStyle messages (WhatsApp, Messenger) or big text / inbox lines.
        var imageUri: Uri? = null
        var videoUri: Uri? = null
        var lastText = ""
        val sb = StringBuilder()
        @Suppress("DEPRECATION")
        val msgs = ex.getParcelableArray(Notification.EXTRA_MESSAGES)
        if (msgs != null && msgs.isNotEmpty()) {
            val list = msgs.filterIsInstance<Bundle>().takeLast(8)
            for (m in list) {
                val text = cs(m, "text") ?: ""
                val sender = senderOf(m)
                val mime = m.getString("type")
                @Suppress("DEPRECATION")
                val u = m.getParcelable<Uri>("uri")
                if (u != null) {                                 // keep the newest picture / video
                    when {
                        mime != null && mime.startsWith("video/") -> { videoUri = u; imageUri = null }
                        mime == null || mime.startsWith("image/") -> { imageUri = u; videoUri = null }
                    }
                }
                lastText = text
                val who = when {
                    sender == null -> myName                     // our own message
                    isGroup -> sender
                    list.any { senderOf(it) == null } -> sender  // 1:1 chat with our replies in between
                    else -> null
                }
                if (sb.isNotEmpty()) sb.append('\n')
                if (who != null) sb.append(who).append(": ")
                sb.append(text)
            }
        }
        if (sb.isEmpty()) {
            val lines = ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            val big = cs(ex, Notification.EXTRA_BIG_TEXT)
            val text = cs(ex, Notification.EXTRA_TEXT)
            when {
                big != null -> sb.append(big)
                lines != null && lines.isNotEmpty() -> sb.append(lines.joinToString("\n"))
                text != null -> sb.append(text)
            }
        }
        val text = clean(sb.toString()).trim()
        if (text.isEmpty()) return null
        if (lastText.isEmpty()) lastText = text.substringAfterLast('\n')

        // Picture: BigPictureStyle (Messenger, many apps), or the picture of a MessagingStyle message (WhatsApp).
        @Suppress("DEPRECATION")
        val pic = ex.getParcelable<Parcelable>(Notification.EXTRA_PICTURE) as? Bitmap
        val picIcon = if (Build.VERSION.SDK_INT >= 31) {
            @Suppress("DEPRECATION")
            ex.getParcelable<Parcelable>(Notification.EXTRA_PICTURE_ICON) as? Icon
        } else null
        val app = appCode(sbn.packageName)
        // Messenger: the photo is sometimes kept under its own key; look for it when the text says a photo was sent
        var extraPic: Any? = null
        if (pic == null && picIcon == null && imageUri == null && videoUri == null && app == Proto.APP_MESSENGER && mentionsMedia(lastText)) {
            extraPic = findPicture(ex, 0)
            Log.i("Extract", "messenger extras: ${ex.keySet()} picture=${extraPic != null}")
        }
        val isVideo = videoUri != null || VIDEO_WORDS.containsMatchIn(lastText)

        return Entry(
            id = id, key = sbn.key, pkg = sbn.packageName, app = appCode(sbn.packageName),
            appName = appLabel(ctx, sbn.packageName), title = clean(title), text = text, isGroup = isGroup,
            reply = findReply(n), imageUri = imageUri, pictureBitmap = pic ?: extraPic as? Bitmap, pictureIcon = picIcon ?: extraPic as? Icon,
            time = if (n.`when` > 0) n.`when` else sbn.postTime, videoUri = videoUri, isVideo = isVideo,
        )
    }

    private val VIDEO_WORDS = Regex("🎥|🎬|📹|\\bvideo\\b|\\breel\\b|فيديو|ريل|مقطع", RegexOption.IGNORE_CASE)
    private val MEDIA_WORDS = Regex("📷|🖼|🎥|📹|photo|picture|image|video|reel|صورة|صوره|فيديو|ريل|مقطع", RegexOption.IGNORE_CASE)
    private fun mentionsMedia(t: String) = MEDIA_WORDS.containsMatchIn(t)

    // keys that hold avatars and app icons, not message pictures
    private val SKIP_KEYS = setOf("android.largeIcon", "android.largeIcon.big", "android.icon", "android.messagingUser",
        "android.messagingStyleUser", "android.people.list", "sender_person", "android.reduced.images")

    /** The first big Bitmap / Icon in the extras (and in bundles inside them). */
    private fun findPicture(b: Bundle, depth: Int): Any? {
        if (depth > 3) return null
        for (k in b.keySet()) {
            if (k in SKIP_KEYS) continue
            @Suppress("DEPRECATION")
            val v = try { b.get(k) } catch (_: Exception) { null } ?: continue
            when (v) {
                is Bitmap -> if (v.width >= 160 && v.height >= 120) return v
                is Icon -> if (Build.VERSION.SDK_INT >= 28 && (v.type == Icon.TYPE_URI || v.type == Icon.TYPE_BITMAP)) return v
                is Bundle -> findPicture(v, depth + 1)?.let { return it }
                is Array<*> -> for (x in v) if (x is Bundle) findPicture(x, depth + 1)?.let { return it }
            }
        }
        return null
    }

    private fun senderOf(m: Bundle): String? {
        if (Build.VERSION.SDK_INT >= 28) {
            @Suppress("DEPRECATION")
            val p = m.getParcelable<Person>("sender_person")
            if (p != null) return p.name?.toString()
        }
        return m.getCharSequence("sender")?.toString()
    }

    /** The "Reply" action with a text input, also looking at the Wear OS actions. */
    fun findReply(n: Notification): Notification.Action? {
        val all = ArrayList<Notification.Action>()
        n.actions?.let { all.addAll(it) }
        try { all.addAll(Notification.WearableExtender(n).actions) } catch (_: Exception) {}
        val withInput = all.filter { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }
        if (Build.VERSION.SDK_INT >= 28) {
            withInput.firstOrNull { it.semanticAction == Notification.Action.SEMANTIC_ACTION_REPLY }?.let { return it }
        }
        return withInput.firstOrNull()
    }

    fun appLabel(ctx: Context, pkg: String): String = try {
        val pm = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) { pkg }

    /**
     * Text cleanup for the watch. Emoji are kept: the watch draws ~380 common ones in colour
     * (others show as a blank space). Skin tones are removed because the watch has only the default colour.
     */
    fun clean(s: String): String {
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            i += Character.charCount(cp)
            when {
                cp in 0x1F3FB..0x1F3FF -> {}            // skin tone modifiers
                cp in 0xE0020..0xE007F -> {}            // tag characters (sub-region flags)
                cp == '\r'.code -> {}
                cp == '\t'.code -> out.append(' ')
                else -> out.appendCodePoint(cp)
            }
        }
        return out.toString().replace(Regex(" {2,}"), " ")
    }

    // ------------------------------------------------------------------ pictures
    /** Loads the picture (or a frame of the video) and makes a JPEG that fits the watch screen. */
    fun loadJpeg(ctx: Context, e: Entry, maxWidth: Int = 300, maxHeight: Int = 200): Boolean {
        val key = maxWidth * 10000 + maxHeight
        if (e.jpeg != null && e.jpegMax == key) return true
        val bmp: Bitmap = try {
            when {
                e.videoUri != null -> videoFrame(ctx, e.videoUri)
                    ?: e.pictureBitmap ?: e.pictureIcon?.let { iconBitmap(ctx, it) }
                e.imageUri != null -> decodeUri(ctx, e.imageUri) ?: thumbnail(ctx, e.imageUri)
                    ?: e.pictureBitmap ?: e.pictureIcon?.let { iconBitmap(ctx, it) }
                e.pictureBitmap != null -> e.pictureBitmap
                e.pictureIcon != null -> iconBitmap(ctx, e.pictureIcon)
                else -> null
            }
        } catch (_: Exception) { null } ?: return false

        val maxW = maxWidth.coerceIn(40, 320).toFloat(); val maxH = maxHeight.coerceIn(40, 320).toFloat()
        val scale = minOf(maxW / bmp.width, maxH / bmp.height, 1f)
        val w = (bmp.width * scale).toInt().coerceAtLeast(1)
        val h = (bmp.height * scale).toInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(bmp, w, h, true)
        var q = 75
        var data: ByteArray
        do {
            val os = ByteArrayOutputStream()
            small.compress(Bitmap.CompressFormat.JPEG, q, os)   // baseline JPEG, which the watch decodes
            data = os.toByteArray()
            q -= 15
        } while (data.size > Proto.IMAGE_MAX_BYTES - 64 && q > 20)
        if (data.size > Proto.IMAGE_MAX_BYTES - 64) return false
        e.imageW = w; e.imageH = h; e.jpeg = data; e.jpegMax = key
        return true
    }

    private fun thumbnail(ctx: Context, u: Uri): Bitmap? =
        if (Build.VERSION.SDK_INT >= 29) try { ctx.contentResolver.loadThumbnail(u, Size(480, 360), null) } catch (_: Exception) { null } else null

    /** A frame from the video (Android's own thumbnail first, then one second into the video). */
    private fun videoFrame(ctx: Context, u: Uri): Bitmap? {
        thumbnail(ctx, u)?.let { return it }
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(ctx, u)
            r.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: r.frameAtTime
        } catch (_: Exception) { null } finally { try { r.release() } catch (_: Exception) {} }
    }

    private fun decodeUri(ctx: Context, u: Uri): Bitmap? = try {
        // Only works when the app shares the picture with notification listeners; otherwise SecurityException.
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, opts) }
        var sample = 1
        while (opts.outWidth / (sample * 2) >= 300 && opts.outHeight / (sample * 2) >= 200) sample *= 2
        val o2 = BitmapFactory.Options().apply { inSampleSize = sample }
        ctx.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, o2) }
    } catch (_: Exception) { null }

    private fun iconBitmap(ctx: Context, icon: Icon): Bitmap? = try {
        val d = icon.loadDrawable(ctx)
        if (d is BitmapDrawable) d.bitmap else d?.let {
            val w = it.intrinsicWidth.coerceIn(1, 1200); val h = it.intrinsicHeight.coerceIn(1, 1200)
            val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = android.graphics.Canvas(b); it.setBounds(0, 0, w, h); it.draw(c); b
        }
    } catch (_: Exception) { null }
}
