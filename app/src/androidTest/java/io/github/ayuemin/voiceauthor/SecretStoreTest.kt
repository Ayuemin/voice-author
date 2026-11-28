package io.github.ayuemin.voiceauthor

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SecretStoreTest {
    @Test fun keyRoundTripsWithoutPlaintextInPreferences() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val secret = "synthetic-test-secret-never-real"
        try {
            SecretStore(context).put(secret)
            assertEquals(secret, SecretStore(context).get())
            val files = java.io.File(context.applicationInfo.dataDir, "shared_prefs").walkTopDown().filter { it.isFile }.toList()
            assertTrue(files.isNotEmpty())
            assertTrue(files.none { it.readText().contains(secret) })
        } finally { SecretStore(context).put("") }
    }
}
