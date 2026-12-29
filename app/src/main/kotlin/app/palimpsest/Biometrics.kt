package app.palimpsest

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.InvalidAlgorithmParameterException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.resume

/**
 * Opening one vault with a fingerprint or a face (spec §10.2). The vault's quick key
 * (Session.quickKey) is kept in one small file, sealed under an Android Keystore key that the
 * phone's secure hardware uses only right after a strong biometric check.
 *
 * There is never more than one: a second would tell how many vaults there are. Which vault it
 * opens is not written anywhere, and the app does not know it either.
 */
class Biometrics(context: Context) {
    enum class Support { NONE, NOT_SET_UP, READY }

    enum class Answer {
        DONE,
        /** Dismissed, or the app left the screen. */
        CANCELLED,
        /** No fingerprint or face is enrolled in the phone. */
        NOT_SET_UP,
        /** The phone's fingerprints changed: the key is gone for good, and so is the file. */
        STALE,
        FAILED,
    }

    private val app = context.applicationContext
    private val file = File(app.filesDir, "biometric.bin")

    private val _on = MutableStateFlow(supported && file.exists())
    val on: StateFlow<Boolean> = _on

    @Volatile
    private var asking: CancellationSignal? = null

    fun support(): Support = when {
        Build.VERSION.SDK_INT >= 30 -> support(app.getSystemService(BiometricManager::class.java)?.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG))
        Build.VERSION.SDK_INT >= 29 -> support(@Suppress("DEPRECATION") app.getSystemService(BiometricManager::class.java)?.canAuthenticate())
        // Android 9 cannot say whether one is enrolled; making the key does (see [enable]).
        supported && app.packageManager.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT) -> Support.READY
        else -> Support.NONE
    }

    @RequiresApi(29)
    private fun support(code: Int?) = when (code) {
        BiometricManager.BIOMETRIC_SUCCESS -> Support.READY
        BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> Support.NOT_SET_UP
        else -> Support.NONE
    }

    /**
     * Asks for a fingerprint or a face and seals what [secret] then gives (null: the vault was
     * locked meanwhile). Replaces what was there before, but only once that worked.
     */
    suspend fun enable(context: Context, secret: () -> ByteArray?): Answer {
        if (Build.VERSION.SDK_INT < 28) return Answer.FAILED
        if (support() == Support.NOT_SET_UP) return Answer.NOT_SET_UP
        val slot = withContext(Dispatchers.IO) { if (read()?.slot == 0) 1 else 0 }
        var kept = false
        try {
            val cipher = withContext(Dispatchers.IO) { Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, newKey(slot)) } }
            val (answer, ready) = ask(context, R.string.bio_enable_prompt, cipher)
            if (ready == null) return answer
            withContext(Dispatchers.IO) {
                val plain = secret() ?: return@withContext
                val sealed = try { ready.doFinal(plain) } finally { plain.fill(0) }
                synchronized(this@Biometrics) {
                    write(Sealed(slot, ready.iv, sealed))
                    kept = true
                    dropKey(1 - slot)
                    _on.value = true
                }
            }
            return if (kept) Answer.DONE else Answer.FAILED
        } catch (e: InvalidAlgorithmParameterException) {
            return Answer.NOT_SET_UP
        } catch (e: java.security.GeneralSecurityException) {
            return Answer.FAILED
        } catch (e: java.security.ProviderException) {
            return Answer.FAILED
        } catch (e: java.io.IOException) {
            return Answer.FAILED
        } finally {
            if (!kept) dropKey(slot)
        }
    }

    /** Asks for a fingerprint or a face; the quick key comes with [Answer.DONE], to be zeroed. */
    suspend fun open(context: Context): Pair<Answer, ByteArray?> {
        if (Build.VERSION.SDK_INT < 28) return Answer.FAILED to null
        try {
            val stored = withContext(Dispatchers.IO) { read() } ?: return stale()
            val cipher = withContext(Dispatchers.IO) {
                val key = keyStore().getKey(alias(stored.slot), null) as? SecretKey ?: return@withContext null
                Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, stored.iv)) }
            } ?: return stale()
            val (answer, ready) = ask(context, R.string.bio_open_prompt, cipher)
            if (ready == null) return answer to null
            return Answer.DONE to withContext(Dispatchers.IO) { ready.doFinal(stored.data) }
        } catch (e: KeyPermanentlyInvalidatedException) {
            return stale()
        } catch (e: UnrecoverableKeyException) {
            return stale()
        } catch (e: java.security.GeneralSecurityException) {
            return Answer.FAILED to null
        } catch (e: java.security.ProviderException) {
            return Answer.FAILED to null
        }
    }

    private fun stale(): Pair<Answer, ByteArray?> {
        forget()
        return Answer.STALE to null
    }

    /** The key first: without it the file is noise, whoever may have a copy of it. */
    @Synchronized
    fun forget() {
        if (!supported) return
        dropKey(0)
        dropKey(1)
        file.delete()
        _on.value = false
    }

    /** The app left the screen: no prompt may stay behind over other apps. */
    fun cancel() {
        asking?.cancel()
    }

    // ---- The prompt ---------------------------------------------------------------------------

    /** The system's own prompt; [cipher] comes back usable, once, if the check passed. */
    @RequiresApi(28)
    private suspend fun ask(context: Context, title: Int, cipher: Cipher): Pair<Answer, Cipher?> = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            cancel()
            val signal = CancellationSignal()
            asking = signal
            fun answer(a: Answer, c: Cipher? = null) {
                if (asking === signal) asking = null
                if (cont.isActive) cont.resume(a to c)
            }
            val callback = object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val c = result.cryptoObject?.cipher
                    answer(if (c != null) Answer.DONE else Answer.FAILED, c)
                }

                // A finger that is not known only makes the prompt ask again; this is the end.
                override fun onAuthenticationError(code: Int, message: CharSequence?) = answer(
                    when (code) {
                        BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED, BiometricPrompt.BIOMETRIC_ERROR_CANCELED,
                        BiometricPrompt.BIOMETRIC_ERROR_TIMEOUT,
                        -> Answer.CANCELLED
                        BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS -> Answer.NOT_SET_UP
                        else -> Answer.FAILED
                    },
                )
            }
            cont.invokeOnCancellation { signal.cancel() }
            BiometricPrompt.Builder(context)
                .setTitle(context.getString(title))
                .setNegativeButton(context.getString(R.string.cancel), context.mainExecutor) { _, _ -> answer(Answer.CANCELLED) }
                .apply { if (Build.VERSION.SDK_INT >= 30) setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG) }
                .build()
                .authenticate(BiometricPrompt.CryptoObject(cipher), signal, context.mainExecutor, callback)
        }
    }

    // ---- The key and the file -----------------------------------------------------------------

    /** [slot]: which of the two Keystore keys sealed it, so a new one never replaces the old before it works. */
    private class Sealed(val slot: Int, val iv: ByteArray, val data: ByteArray)

    private fun read(): Sealed? {
        val b = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (b.size <= 1 + IV_LEN || b[0] !in 0..1) return null
        return Sealed(b[0].toInt(), b.copyOfRange(1, 1 + IV_LEN), b.copyOfRange(1 + IV_LEN, b.size))
    }

    private fun write(s: Sealed) {
        check(s.iv.size == IV_LEN) { "unexpected IV" }
        val next = File(file.path + ".new")
        FileOutputStream(next).use {
            it.write(byteArrayOf(s.slot.toByte()) + s.iv + s.data)
            it.fd.sync()
        }
        if (!next.renameTo(file)) throw java.io.IOException("rename failed")
    }

    private fun alias(slot: Int) = "biometric-$slot"

    private fun keyStore() = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun dropKey(slot: Int) {
        runCatching { keyStore().deleteEntry(alias(slot)) }
    }

    /** Used only right after a strong check, once per check; gone when a finger or face is enrolled. */
    @RequiresApi(28)
    private fun newKey(slot: Int): SecretKey {
        val spec = KeyGenParameterSpec.Builder(alias(slot), KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
            .apply { if (Build.VERSION.SDK_INT >= 30) setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG) }
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply { init(spec) }.generateKey()
    }

    private companion object {
        /** The system prompt with a Keystore cipher came with Android 9. */
        val supported = Build.VERSION.SDK_INT >= 28
        const val PROVIDER = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_LEN = 12
        const val TAG_BITS = 128
    }
}
