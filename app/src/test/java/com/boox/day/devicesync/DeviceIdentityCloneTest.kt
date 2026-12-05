package com.boox.day.devicesync

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DeviceIdentityCloneTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun signerForKey(secret: String): DeviceIdentityStore.HmacSigner =
        DeviceIdentityStore.HmacSigner { data ->
            Mac.getInstance("HmacSHA256").apply {
                init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            }.doFinal(data)
        }

    @Test
    fun sameTabletKeepsDeviceIdWhileClonedPrefsOnSecondTabletMintsFreshIdAndResetsSeq() {
        val prefs = context.getSharedPreferences("device_sync_clone_test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        var seqNum = 1
        val tabletA = DeviceIdentityStore(
            prefs = prefs,
            hmacSigner = signerForKey("tablet-A-keystore-key"),
            defaultModelName = { "BOOX Go 10.3" },
            uuidGenerator = { "device-uuid-${seqNum++}" }
        )

        val first = tabletA.ensureIdentity()
        assertFalse(first.wasClonedReset)
        assertEquals("device-uuid-1", first.deviceId)
        tabletA.lastUploadedSeq = 42L

        // Restart on same tablet -> keeps exact ID and sequence watermark
        val restartOnA = tabletA.ensureIdentity()
        assertFalse(restartOnA.wasClonedReset)
        assertEquals("device-uuid-1", restartOnA.deviceId)
        assertEquals(42L, tabletA.lastUploadedSeq)

        // OEM transfer clones `prefs` onto Tablet B (which has a different Android Keystore key!)
        val tabletB = DeviceIdentityStore(
            prefs = prefs,
            hmacSigner = signerForKey("tablet-B-different-keystore-key"),
            defaultModelName = { "BOOX Palma 3" },
            uuidGenerator = { "device-uuid-${seqNum++}" }
        )
        val afterClone = tabletB.ensureIdentity()
        assertTrue("Cloned prefs must be detected via Keystore HMAC mismatch", afterClone.wasClonedReset)
        assertNotEquals(first.deviceId, afterClone.deviceId)
        assertEquals(0L, tabletB.lastUploadedSeq)
    }
}
