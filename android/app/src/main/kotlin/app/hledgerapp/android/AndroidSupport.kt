package app.hledgerapp.android

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import app.hledgerapp.model.AppSettings
import app.hledgerapp.model.Platform
import app.hledgerapp.model.SettingsStore
import java.io.File
import java.security.KeyStore
import java.time.ZoneId
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class AndroidPlatform(private val context: Context) : Platform {
    /** Unpacked by Android at install time because the manifest sets extractNativeLibs. */
    override val hledgerBinary: File get() = File(context.applicationInfo.nativeLibraryDir, "libhledger.so")
    override val filesDir: File get() = context.filesDir
    override val zone: ZoneId get() = ZoneId.systemDefault()
    override fun hasAllFilesAccess(): Boolean = Environment.isExternalStorageManager()
}

/** Settings as JSON in shared preferences; the git token encrypted with a key that never leaves the Keystore. */
class AndroidSettingsStore(context: Context) : SettingsStore {
    private val prefs = context.getSharedPreferences("ledger", Context.MODE_PRIVATE)

    override fun load(): AppSettings = AppSettings.fromJson(prefs.getString("settings", null))
    override fun save(settings: AppSettings) { prefs.edit().putString("settings", settings.toJson()).apply() }

    override fun token(): String? {
        val blob = prefs.getString("token", null) ?: return null
        return runCatching {
            val raw = Base64.decode(blob, Base64.NO_WRAP)
            val iv = raw.copyOfRange(0, 12)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            String(c.doFinal(raw.copyOfRange(12, raw.size)), Charsets.UTF_8)
        }.getOrNull()
    }

    override fun setToken(token: String?) {
        if (token.isNullOrEmpty()) { prefs.edit().remove("token").apply(); return }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val out = c.iv + c.doFinal(token.toByteArray(Charsets.UTF_8))
        prefs.edit().putString("token", Base64.encodeToString(out, Base64.NO_WRAP)).apply()
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private companion object { const val ALIAS = "ledger-git-token" }
}

object TreePaths {
    /**
     * The folder picker returns a document tree URI; hledger needs a real path. Internal storage
     * ("primary:Ledger") and SD cards ("1234-ABCD:Ledger") map to paths; anything else (cloud providers) doesn't.
     */
    fun toPath(uri: Uri): String? {
        if (uri.authority != "com.android.externalstorage.documents") return null
        val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
        val volume = id.substringBefore(':')
        val rel = id.substringAfter(':', "")
        val base = if (volume.equals("primary", ignoreCase = true)) Environment.getExternalStorageDirectory().absolutePath else "/storage/$volume"
        return if (rel.isEmpty()) base else "$base/$rel"
    }
}

/**
 * The app's words for what is drawn outside Compose (widgets, notifications), following the language setting.
 */
fun appStrings(context: Context): app.hledgerapp.ui.Strings =
    when (AndroidSettingsStore(context).load().language) {
        app.hledgerapp.model.LanguageChoice.English -> app.hledgerapp.ui.Strings()
        app.hledgerapp.model.LanguageChoice.Indonesian -> app.hledgerapp.ui.IndonesianStrings
        app.hledgerapp.model.LanguageChoice.System -> app.hledgerapp.ui.stringsFor(context.resources.configuration.locales[0].language)
    }
