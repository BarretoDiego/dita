package dev.barreto.voicekeyboard

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.UriMatcher
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor

/**
 * Expõe os pacotes do Dita para o WhatsApp, no contrato do app de exemplo oficial
 * (github.com/WhatsApp/stickers). O WhatsApp só lê; nada sai do aparelho.
 */
class WhatsAppStickerProvider : ContentProvider() {
    private lateinit var matcher: UriMatcher
    private lateinit var store: StickerStore

    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        store = StickerStore(ctx)
        val auth = authority(ctx)
        matcher = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(auth, METADATA, ALL)
            addURI(auth, "$METADATA/*", ONE)
            addURI(auth, "$STICKERS/*", LIST)
            addURI(auth, "$ASSETS/*/*", ASSET)
        }
        return true
    }

    private fun waPacks() = store.packs().filter { it.whatsAppReady }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? =
        when (matcher.match(uri)) {
            ALL -> packCursor(waPacks())
            ONE -> packCursor(waPacks().filter { it.id == uri.lastPathSegment })
            LIST -> {
                val c = MatrixCursor(arrayOf(FILE_NAME, EMOJI, ACCESSIBILITY))
                waPacks().firstOrNull { it.id == uri.lastPathSegment }?.stickers?.filter { it.fitsWhatsApp }?.take(30)?.forEach {
                    c.addRow(arrayOf(it.file, it.emojis.joinToString(","), it.emojis.firstOrNull() ?: "figurinha"))
                }
                c
            }
            else -> null
        }

    private fun packCursor(packs: List<StickerPack>): Cursor {
        val c = MatrixCursor(
            arrayOf(
                IDENTIFIER, NAME, PUBLISHER, ICON, ANDROID_LINK, IOS_LINK, EMAIL, WEBSITE, PRIVACY, LICENSE,
                IMAGE_DATA_VERSION, AVOID_CACHE, ANIMATED,
            ),
        )
        for (p in packs) {
            c.addRow(
                arrayOf<Any>(
                    p.id, p.name.take(128), p.publisher.take(128).ifBlank { "Dita" }, "tray.png", "", "", "", "", "", "",
                    p.version.toString(), 0, if (p.animated) 1 else 0,
                ),
            )
        }
        return c
    }

    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor? {
        if (matcher.match(uri) != ASSET) return null
        val seg = uri.pathSegments
        val packId = seg[seg.size - 2]
        val name = seg[seg.size - 1]
        if (name.contains('/') || name.contains("..") || packId.contains("..")) return null
        val f = store.file(packId, name)
        if (!f.exists()) return null
        return AssetFileDescriptor(ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY), 0, f.length())
    }

    override fun getType(uri: Uri): String? {
        val auth = context?.let(::authority) ?: return null
        return when (matcher.match(uri)) {
            ALL -> "vnd.android.cursor.dir/vnd.$auth.$METADATA"
            ONE -> "vnd.android.cursor.item/vnd.$auth.$METADATA"
            LIST -> "vnd.android.cursor.dir/vnd.$auth.$STICKERS"
            ASSET -> if (uri.lastPathSegment?.endsWith(".png") == true) "image/png" else "image/webp"
            else -> null
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException()

    companion object {
        fun authority(ctx: Context) = "${ctx.packageName}.stickercontentprovider"

        private const val METADATA = "metadata"
        private const val STICKERS = "stickers"
        private const val ASSETS = "stickers_asset"
        private const val ALL = 1
        private const val ONE = 2
        private const val LIST = 3
        private const val ASSET = 4

        private const val IDENTIFIER = "sticker_pack_identifier"
        private const val NAME = "sticker_pack_name"
        private const val PUBLISHER = "sticker_pack_publisher"
        private const val ICON = "sticker_pack_icon"
        private const val ANDROID_LINK = "android_play_store_link"
        private const val IOS_LINK = "ios_app_download_link"
        private const val EMAIL = "sticker_pack_publisher_email"
        private const val WEBSITE = "sticker_pack_publisher_website"
        private const val PRIVACY = "sticker_pack_privacy_policy_website"
        private const val LICENSE = "sticker_pack_license_agreement_website"
        private const val IMAGE_DATA_VERSION = "image_data_version"
        private const val AVOID_CACHE = "whatsapp_will_not_cache_stickers"
        private const val ANIMATED = "animated_sticker_pack"
        private const val FILE_NAME = "sticker_file_name"
        private const val EMOJI = "sticker_emoji"
        private const val ACCESSIBILITY = "sticker_accessibility_text"

        val WHATSAPP_PACKAGES = listOf("com.whatsapp", "com.whatsapp.w4b")

        /** Intent que abre o WhatsApp perguntando se quer adicionar o pacote. */
        fun addIntent(ctx: Context, pack: StickerPack, whatsappPackage: String? = null): Intent =
            Intent("com.whatsapp.intent.action.ENABLE_STICKER_PACK").apply {
                putExtra("sticker_pack_id", pack.id)
                putExtra("sticker_pack_authority", authority(ctx))
                putExtra("sticker_pack_name", pack.name)
                if (whatsappPackage != null) setPackage(whatsappPackage)
            }

        fun installedWhatsApps(ctx: Context): List<String> =
            WHATSAPP_PACKAGES.filter { runCatching { ctx.packageManager.getPackageInfo(it, 0) }.isSuccess }
    }
}
