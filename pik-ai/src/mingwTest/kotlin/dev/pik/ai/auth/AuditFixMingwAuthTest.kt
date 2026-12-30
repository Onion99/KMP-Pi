package dev.pik.ai.auth

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuditFixMingwAuthTest {

    @Test
    fun windowsNativeCredentialStoreHandlesUnicodeChineseDirectoryPath() = runBlocking {
        val base = nativeHomeDir().trimEnd('\\', '/')
        val testDir = "$base\\.pik-audit-test-测试用户-${dev.pik.ai.util.uuidv7()}"
        val authFile = "$testDir\\auth.json"
        try {
            val store = defaultCredentialStore(agentDir = testDir)
            store.modify("openai") { ApiKeyCredential(key = "sk-utf16-测试密钥-123") }

            assertTrue(nativeIsRegularFile(authFile), "auth.json must exist at UTF-16 path $authFile")
            val loaded = store.read("openai")
            val apiKey = assertIs<ApiKeyCredential>(loaded)
            assertEquals("sk-utf16-测试密钥-123", apiKey.key)

            // Re-open fresh store instance against the same Unicode path to prove disk persistence + stat cache
            val freshStore = defaultCredentialStore(agentDir = testDir)
            val reloaded = assertIs<ApiKeyCredential>(freshStore.readSyncOrNull("openai"))
            assertEquals("sk-utf16-测试密钥-123", reloaded.key)

            // Update again (exercises MoveFileExW replace-existing on UTF-16 path)
            freshStore.modify("openai") { ApiKeyCredential(key = "sk-updated-中文") }
            val updated = assertIs<ApiKeyCredential>(freshStore.read("openai"))
            assertEquals("sk-updated-中文", updated.key)

            // Delete
            freshStore.delete("openai")
            assertNull(freshStore.read("openai"))
        } finally {
            nativeRemoveFile(authFile)
            platform.windows.RemoveDirectoryW(testDir)
        }
    }
}
