/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.clipboard

import android.content.ClipData
import android.os.Looper
import androidx.paging.PagingSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.fcitx.fcitx5.android.FcitxApplication
import org.fcitx.fcitx5.android.data.clipboard.db.ClipboardEntry
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.ui.main.settings.behavior.editor.EditorApplicationShadow
import org.fcitx.fcitx5.android.utils.appContext
import org.fcitx.fcitx5.android.utils.clipboardManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 28], application = FcitxApplication::class, shadows = [EditorApplicationShadow::class])
@Suppress("DEPRECATION") // Robolectric 4.17 弃用了 @SQLiteMode，暂无替代注解。
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ClipboardUrlHistoryTest {
    private suspend fun search(query: String): List<ClipboardEntry> =
        (ClipboardManager.entries(ClipboardCategory.All, query).load(PagingSource.LoadParams.Refresh(null, 16, false))
            as PagingSource.LoadResult.Page<Int, ClipboardEntry>).data

    private suspend fun finishWork() {
        shadowOf(Looper.getMainLooper()).idle()
        withTimeout(10_000) {
            ClipboardManager.coroutineContext[Job]!!.children.toList().forEach { it.join() }
        }
    }

    @Test fun firstSystemCopyIsFilteredWithoutPluginsAndPluginsSeeTheFilteredUrl() = runBlocking {
        ClipboardManager.init(appContext)
        val oldTransformer = ClipboardManager.transformer
        val marker = UUID.randomUUID().toString()
        try {
            ClipboardManager.transformer = null
            val plain = "https://example.test/?id=$marker&value=a%26b"
            appContext.clipboardManager.setPrimaryClip(ClipData.newPlainText("fixture", "$plain&utm_source=pc"))
            ClipboardManager.onPrimaryClipChanged()
            finishWork()
            assertEquals(plain, search(marker).single().text)

            val observed = AtomicReference<String>()
            ClipboardManager.transformer = { text ->
                assertNotSame(Looper.getMainLooper().thread, Thread.currentThread())
                observed.set(text)
                "$text&plugin=1"
            }
            val second = "https://example.test/?id=$marker-second&value=%2526"
            // Robolectric's clock is fixed; give independent copies distinct platform
            // timestamps so the production duplicate-notification guard can distinguish them.
            ShadowSystemClock.advanceBy(Duration.ofMillis(1))
            appContext.clipboardManager.setPrimaryClip(ClipData.newPlainText("fixture", "$second&utm_source=pc"))
            ClipboardManager.onPrimaryClipChanged()
            finishWork()
            assertEquals(second, observed.get())
            assertEquals("$second&plugin=1", search("$marker-second").single().text)
        } finally {
            ClipboardManager.transformer = oldTransformer
            finishWork()
            ClipboardManager.closeDatabase()
        }
    }

    @Test
    @Config(sdk = [28])
    fun systemCopyStoresEnabledPartsBelowTheOriginalAndSkipsSensitiveText() = runBlocking {
        ClipboardManager.init(appContext)
        val prefs = AppPrefs.getInstance().clipboard
        val previousUrls = prefs.clipboardExtractUrl.getValue()
        val previousEmails = prefs.clipboardExtractEmail.getValue()
        suspend fun copy(text: String, sensitive: Boolean = false) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(50))
            appContext.clipboardManager.setPrimaryClip(plainTextClip(text, sensitive))
            ClipboardManager.onPrimaryClipChanged()
            finishWork()
        }
        try {
            val marker = UUID.randomUUID().toString()
            val url = "https://${marker}.test/info"
            val email = "hello@${marker}.test"
            val original = "联系 $email，详情 $url"
            prefs.clipboardExtractUrl.setValue(true)
            prefs.clipboardExtractEmail.setValue(true)
            copy(original)
            assertEquals(listOf(original, email, url), search(marker).map { it.text })
            assertEquals(original, ClipboardManager.lastEntry?.text)

            val secretMarker = "$marker-secret"
            val sensitive = "私密地址 hello@${secretMarker}.test，网址 https://${secretMarker}.test"
            copy(sensitive, sensitive = true)
            val privateEntry = search(secretMarker).single()
            assertEquals(sensitive, privateEntry.text)
            assertTrue(privateEntry.sensitive)
        } finally {
            prefs.clipboardExtractUrl.setValue(previousUrls)
            prefs.clipboardExtractEmail.setValue(previousEmails)
            finishWork()
            ClipboardManager.closeDatabase()
        }
    }
}
