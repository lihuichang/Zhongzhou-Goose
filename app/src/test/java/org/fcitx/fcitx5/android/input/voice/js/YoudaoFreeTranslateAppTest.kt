/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.input.voice.js

import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Runs the bundled translation App through the production QuickJS prelude without Android UI. */
class YoudaoFreeTranslateAppTest {
    private val assetDir = File("src/main/assets/bundled/js-apps")
    private val scriptFile = File(assetDir, "youdao-free-translate.js")
    private val manifestFile = File(assetDir, "youdao-free-translate.json")
    private val script by lazy { scriptFile.readText() }

    companion object {
        private const val SIGNING_KEY = "fixture-signing-key"
        private const val AES_KEY = "fixture-aes-key"
        private const val AES_IV = "fixture-aes-iv"

        private fun response(body: String, status: Int = 200) = buildJsonObject {
            put("status", status)
            put("body", body)
        }.toString()

        private fun md5(value: String): ByteArray =
            MessageDigest.getInstance("MD5").digest(value.toByteArray(Charsets.UTF_8))

        private fun encryptedResponse(body: String): String {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(md5(AES_KEY), "AES"), IvParameterSpec(md5(AES_IV)))
            return response(Base64.getUrlEncoder().withoutPadding().encodeToString(cipher.doFinal(body.toByteArray(Charsets.UTF_8))))
        }

        private fun translation(vararg rows: String): String = encryptedResponse(buildJsonObject {
            put("code", 0)
            put("translateResult", kotlinx.serialization.json.buildJsonArray {
                rows.forEach { text -> add(kotlinx.serialization.json.buildJsonArray {
                    add(buildJsonObject { put("tgt", text) })
                }) }
            })
        }.toString())

        private fun form(value: String): Map<String, String> = value.split('&').associate { pair ->
            val pieces = pair.split('=', limit = 2)
            URLDecoder.decode(pieces[0], "UTF-8") to URLDecoder.decode(pieces.getOrElse(1) { "" }, "UTF-8")
        }
    }

    private class Harness(
        script: String,
        private val selection: String = "",
        private val rejectPreview: Boolean = false,
        private val firstRequestDelayMs: Long = 0,
    ) : AutoCloseable {
        private val js = JsVoiceRuntime.create()
        val editorCalls = mutableListOf<Pair<String, String>>()
        val httpRequests = mutableListOf<JsonObject>()
        var keyResponse = response(buildJsonObject {
            put("code", 0)
            put("data", buildJsonObject {
                put("secretKey", SIGNING_KEY)
                put("aesKey", AES_KEY)
                put("aesIv", AES_IV)
            })
        }.toString())
        var httpResponse = translation("你好")

        init {
            JsVoiceStubNatives.install(js, "zh-CN")
            // Plain JVM tests do not provide Android's android.util.Base64 implementation.
            js.function("__n_base64Utf8") { args ->
                String(Base64.getDecoder().decode(args[0].toString()), Charsets.UTF_8)
            }
            js.function("__n_appEditor") { args ->
                val method = args[0].toString()
                val value = args[1].toString()
                editorCalls += method to value
                if (method == "setComposition" && rejectPreview) error("Editor rejected preview")
                if (method == "getSelection") selection else null
            }
            js.asyncFunction("__n_appHttp") { args ->
                val request = Json.parseToJsonElement(args[0].toString()).jsonObject
                httpRequests += request
                if (httpRequests.size == 1 && firstRequestDelayMs > 0) delay(firstRequestDelayMs)
                when {
                    request.text("url") == "https://fanyi.youdao.com/" -> response("<html></html>")
                    request.text("url").contains("/webtranslate/key?") -> keyResponse
                    else -> httpResponse
                }
            }
            runBlocking { JsVoiceRuntime.initialize(js, JsVoicePrelude.SOURCE + "\n" + script) }
            JsVoiceRuntime.prepareAppCallbacks(js)
        }

        suspend fun invoke(
            event: String,
            input: String = "",
            target: String = "auto",
            defaultTarget: String = "auto",
            timeoutMs: Long = 5_000,
        ): JsonObject {
            val context = buildJsonObject {
                put("appId", "youdao_translate")
                put("event", event)
                put("settings", buildJsonObject { put("defaultTarget", defaultTarget) })
                put("values", buildJsonObject {
                    put("input", input)
                    put("target", target)
                })
            }
            val outcome = JsVoiceInvoker.call(
                evaluate = { code -> js.evaluate<String>(code) },
                name = "app",
                argJson = context.toString(),
                timeoutMs = timeoutMs,
            )
            assertNull(outcome.error)
            return outcome.result!!.jsonObject
        }

        override fun close() {
            js.close()
        }

        suspend fun disableSessionCookies() {
            js.evaluate<String>("foxy.capabilities.http.sessionCookies = false; 'ok'")
        }
    }

    @Test
    fun scriptMetadataMatchesBundledManifest() = runBlocking {
        val inspected = JsVoiceImporter.inspect(script, "zh-CN", emptySet()) as JsVoiceImportResult.Success
        val manifest = requireNotNull(JsVoicePluginMeta.parse(manifestFile.readText()))

        assertEquals(manifest, inspected.meta)
        assertEquals("youdao-free-translate", inspected.meta.id)
        assertEquals("有道翻译（网页版）", inspected.meta.name)
        assertEquals("有道翻译（网页版）", inspected.meta.apps.single().label)
        assertEquals(listOf("fanyi.youdao.com", "dict.youdao.com"), inspected.meta.hosts)
        assertNull(inspected.meta.voiceAsr)
        assertEquals(
            setOf("editor.read_selection", "editor.composition", "editor.commit", "network.request"),
            inspected.meta.apps.single().permissions,
        )
        assertEquals("youdao_translate", inspected.meta.apps.single().id)
        assertEquals(1, inspected.fieldCount)
    }

    @Test
    fun openDoesNotSendTextAndSuccessfulTranslationNeedsExplicitConfirmation() = runBlocking {
        Harness(script, selection = "hello").use { harness ->
            val opened = harness.invoke("open")
            assertTrue(opened.containsKey("layout"))
            assertTrue(opened.toString().contains("有道翻译（网页版）"))
            assertFalse(opened.toString().contains("翻译方向"))
            assertFalse(opened.toString().contains("仅点击"))
            assertTrue(opened.toString().contains("原文"))
            assertTrue(opened.toString().contains("\"maxWidth\":380"))
            assertTrue(opened.toString().contains("\"maxHeight\":440"))
            assertTrue(harness.httpRequests.isEmpty())
            assertEquals(listOf("getSelection" to ""), harness.editorCalls)

            val translated = harness.invoke("translate", input = "hello", target = "zh-CHS")
            assertEquals(3, harness.httpRequests.size)
            assertEquals("https://fanyi.youdao.com/", harness.httpRequests.first().text("url"))
            assertTrue(harness.httpRequests.all { it["sessionCookies"]!!.jsonPrimitive.boolean })
            val keyRequest = harness.httpRequests[1]
            assertTrue(keyRequest.text("url").startsWith("https://dict.youdao.com/webtranslate/key?"))
            assertEquals("GET", keyRequest.text("method"))
            assertFalse(keyRequest.text("url").contains("hello"))
            val keyParams = form(keyRequest.text("url").substringAfter('?'))
            assertEquals("webfanyi-key-getter-2025", keyParams["keyid"])
            assertEquals(md5("client=fanyideskweb&mysticTime=${keyParams["mysticTime"]}&product=webfanyi&key=yU5nT5dK3eZ1pI4j")
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }, keyParams["sign"])
            val request = harness.httpRequests.last()
            assertEquals("https://dict.youdao.com/webtranslate", request.text("url"))
            assertEquals("POST", request.text("method"))
            val params = form(request.text("body"))
            assertEquals("hello", params["i"])
            assertEquals("auto", params["from"])
            assertEquals("zh-CHS", params["to"])
            assertEquals(md5("client=fanyideskweb&mysticTime=${params["mysticTime"]}&product=webfanyi&key=$SIGNING_KEY")
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }, params["sign"])
            assertEquals("setComposition" to "你好", harness.editorCalls.last())
            assertFalse(harness.editorCalls.any { it.first == "commit" })
            assertTrue(translated.toString().contains("\"id\":\"input\""))
            assertTrue(translated.toString().contains("\"label\":\"原文\""))
            assertTrue(translated.toString().contains("\"value\":\"hello\""))
            assertTrue(translated.toString().contains("\"label\":\"译文\""))
            assertTrue(translated.toString().contains("\"value\":\"你好\""))
            assertTrue(translated.toString().contains("\"readOnly\":true"))
            assertTrue(translated.toString().contains("\"id\":\"use_result\""))
            assertTrue(translated.toString().contains("\"label\":\"作原文\""))
            assertTrue(translated.toString().contains("\"label\":\"再译\""))
            assertTrue(translated.toString().contains("\"label\":\"替换\""))
            assertFalse(translated.toString().contains("\"icon\":\"send\""))
            assertFalse(translated.toString().contains("\"icon\":\"check\""))
            assertFalse(translated.toString().contains("译文已生成"))

            val confirmed = harness.invoke("confirm", input = "hello", target = "zh-CHS")
            assertTrue(confirmed["close"]!!.jsonPrimitive.boolean)
            assertEquals("commit" to "你好", harness.editorCalls.last())
        }
    }

    @Test
    fun rejectedTemporaryPreviewKeepsTranslationVisibleAndConfirmable() = runBlocking {
        Harness(script, rejectPreview = true).use { harness ->
            val translated = harness.invoke("translate", input = "hello", target = "zh-CHS")

            assertEquals("setComposition" to "你好", harness.editorCalls.last())
            assertTrue(translated.toString().contains("\"label\":\"原文\""))
            assertTrue(translated.toString().contains("\"value\":\"hello\""))
            assertTrue(translated.toString().contains("\"label\":\"译文\""))
            assertTrue(translated.toString().contains("\"value\":\"你好\""))
            assertTrue(translated.toString().contains("当前输入框不支持临时预览"))
            assertTrue(translated.toString().contains("\"id\":\"confirm\""))
            assertFalse(translated.toString().contains("翻译失败"))

            val confirmed = harness.invoke("confirm", input = "hello", target = "zh-CHS")
            assertTrue(confirmed["close"]!!.jsonPrimitive.boolean)
            assertEquals("commit" to "你好", harness.editorCalls.last())
        }
    }

    @Test
    fun originalAndTranslationAreBothVisibleAfterTranslation() = runBlocking {
        Harness(script).use { harness ->
            harness.invoke("open")
            val translated = harness.invoke("translate", input = "hello", target = "zh-CHS")
            val fields = translated.getValue("layout").jsonObject.getValue("children").jsonArray.map { it.jsonObject }
            assertEquals(listOf("input", "result"), fields.filter { it.text("type") == "input" }.map { it.text("id") })
            assertTrue(translated.toString().contains("\"label\":\"插入\""))
            assertEquals(3, harness.httpRequests.size)
            assertEquals("setComposition" to "你好", harness.editorCalls.last())
            assertFalse(harness.editorCalls.any { it.first == "commit" })
            assertTrue(translated.toString().contains("\"value\":\"hello\""))
            assertTrue(translated.toString().contains("\"value\":\"你好\""))
            assertTrue(translated.toString().contains("\"readOnly\":true"))
            assertTrue(translated.toString().contains("use_result"))
        }
    }

    @Test
    fun everyCloseAliasClearsUnconfirmedPreview() = runBlocking {
        for (event in listOf("close", "cancel", "dismiss")) {
            Harness(script).use { harness ->
                harness.invoke("translate", input = "hello", target = "zh-CHS")
                assertEquals("setComposition" to "你好", harness.editorCalls.last())

                val closed = harness.invoke(event, input = "你好", target = "zh-CHS")
                assertTrue(closed["close"]!!.jsonPrimitive.boolean)
                assertEquals("clearComposition" to "", harness.editorCalls.last())
                assertFalse(harness.editorCalls.any { it.first == "commit" })
            }
        }
    }

    @Test
    fun changingInputOrTargetInvalidatesOldResult() = runBlocking {
        suspend fun verifyChanged(input: String, target: String) {
            Harness(script).use { harness ->
                harness.invoke("translate", input = "hello", target = "zh-CHS")
                val rejected = harness.invoke("confirm", input = input, target = target)
                assertEquals("clearComposition" to "", harness.editorCalls.last())
                assertTrue(rejected.toString().contains("请重新翻译"))
                assertFalse(harness.editorCalls.any { it.first == "commit" })
            }
        }

        verifyChanged(input = "changed", target = "zh-CHS")
        verifyChanged(input = "你好", target = "ja")
    }

    @Test
    fun translatedTextCanBeTranslatedAgainToAnotherLanguage() = runBlocking {
        Harness(script).use { harness ->
            harness.invoke("translate", input = "hello", target = "zh-CHS")
            val reused = harness.invoke("use_result", input = "hello", target = "zh-CHS")
            assertTrue(reused.toString().contains("\"value\":\"你好\""))
            assertFalse(reused.toString().contains("\"id\":\"result\""))
            harness.httpResponse = translation("こんにちは")

            val second = harness.invoke("translate", input = "你好", target = "ja")

            assertEquals(6, harness.httpRequests.size)
            assertEquals("ja", form(harness.httpRequests.last().text("body"))["to"])
            assertEquals("你好", form(harness.httpRequests.last().text("body"))["i"])
            assertTrue(second.toString().contains("\"value\":\"こんにちは\""))
            assertEquals("setComposition" to "こんにちは", harness.editorCalls.last())

            val confirmed = harness.invoke("confirm", input = "你好", target = "ja")
            assertTrue(confirmed["close"]!!.jsonPrimitive.boolean)
            assertEquals("commit" to "こんにちは", harness.editorCalls.last())
        }
    }

    @Test
    fun languagePrefixOverridesOnlyTheRequestAndResultStillConfirms() = runBlocking {
        Harness(script).use { harness ->
            harness.httpResponse = translation("Hello")

            val translated = harness.invoke("translate", input = "英 你好", target = "ja")
            assertEquals("en", form(harness.httpRequests.last().text("body"))["to"])
            assertEquals("你好", form(harness.httpRequests.last().text("body"))["i"])
            assertTrue(translated.toString().contains("\"value\":\"Hello\""))

            val confirmed = harness.invoke("confirm", input = "英 你好", target = "ja")
            assertTrue(confirmed["close"]!!.jsonPrimitive.boolean)
            assertEquals("commit" to "Hello", harness.editorCalls.last())
        }
    }

    @Test
    fun languagePrefixesRequireADelimiterAndRequestTextIsUrlEncoded() = runBlocking {
        val cases = listOf(
            Triple("英 你好", "en", "%E4%BD%A0%E5%A5%BD"),
            Triple("日：你好", "ja", "%E4%BD%A0%E5%A5%BD"),
            Triple("英语很好", "auto", "%E8%8B%B1%E8%AF%AD%E5%BE%88%E5%A5%BD"),
            Triple("a&b=c?#中文", "auto", "a%26b%3Dc%3F%23%E4%B8%AD%E6%96%87"),
        )
        for ((input, expectedTarget, expectedText) in cases) {
            Harness(script).use { harness ->
                harness.invoke("translate", input = input, target = "auto")
                val body = harness.httpRequests.last().text("body")
                assertTrue(body.contains("i=$expectedText"))
                assertEquals(expectedTarget, form(body)["to"])
            }
        }
    }

    @Test
    fun unsupportedDemoTargetsAreNotOffered() = runBlocking {
        Harness(script).use { harness ->
            val opened = harness.invoke("open", defaultTarget = "zh-CHT")
            val rendered = opened.toString()

            assertFalse(rendered.contains("繁体中文"))
            assertFalse(rendered.contains("意大利语"))
            assertTrue(rendered.contains("\"id\":\"target\""))
            assertTrue(rendered.contains("\"value\":\"auto\""))
        }
    }

    @Test
    fun errorResponseStaysInPanelWithoutPreviewOrCommit() = runBlocking {
        Harness(script).use { harness ->
            harness.httpResponse = buildJsonObject {
                put("status", 429)
                put("body", "rate limited")
            }.toString()

            val result = harness.invoke("translate", input = "hello", target = "zh-CHS")
            assertEquals(3, harness.httpRequests.size)
            assertTrue(result.toString().contains("频率限制"))
            assertTrue(result.toString().contains("不表示所选语言不受支持"))
            assertFalse(harness.editorCalls.any { it.first == "setComposition" })
            assertFalse(harness.editorCalls.any { it.first == "commit" })
            assertEquals("clearComposition" to "", harness.editorCalls.last())
        }
    }

    @Test
    fun bothHttpAndBodyRateLimitsHaveTheSameClearExplanation() = runBlocking {
        val responses = listOf(
            buildJsonObject { put("status", 411); put("body", "rate limited") }.toString(),
            buildJsonObject {
                put("status", 200)
                put("body", """{"code":411,"msg":"请求频率过快"}""")
            }.toString(),
        )
        for (response in responses) {
            Harness(script).use { harness ->
                harness.httpResponse = response
                val result = harness.invoke("translate", input = "hello", target = "zh-CHS")

                assertTrue(result.toString().contains("频率限制"))
                assertTrue(result.toString().contains("不表示所选语言不受支持"))
                assertFalse(harness.editorCalls.any { it.first == "setComposition" })
                assertFalse(harness.editorCalls.any { it.first == "commit" })
            }
        }
    }

    @Test
    fun encryptedMultilineUnicodeResultPreservesLines() = runBlocking {
        Harness(script).use { harness ->
            harness.httpResponse = translation("第一行😀\n", "second line & more")
            val result = harness.invoke("translate", input = "hello", target = "zh-CHS")
            assertEquals("setComposition" to "第一行😀\nsecond line & more", harness.editorCalls.last())
            assertFalse(result.toString().contains("翻译失败"))
        }
    }

    @Test
    fun formEscapesPunctuationAndSpacesForTheWebService() = runBlocking {
        Harness(script).use { harness ->
            harness.invoke("translate", input = "Hello! (world) & friends", target = "zh-CHS")
            val body = harness.httpRequests.last().text("body")
            assertTrue(body.contains("i=Hello%21+%28world%29+%26+friends"))
            assertEquals("Hello! (world) & friends", form(body)["i"])
        }
    }

    @Test
    fun slowHttpRequestDoesNotInheritTheInitializationTimeout() = runBlocking {
        Harness(script, firstRequestDelayMs = 2_200).use { harness ->
            val result = harness.invoke("translate", input = "hello", target = "zh-CHS", timeoutMs = 10_000)
            assertEquals(3, harness.httpRequests.size)
            assertEquals("setComposition" to "你好", harness.editorCalls.last())
            assertFalse(result.toString().contains("翻译失败"))
        }
    }

    @Test
    fun keyFailureDoesNotSendUserTextAndMalformedCipherCannotBeCommitted() = runBlocking {
        Harness(script).use { harness ->
            harness.keyResponse = response("""{"code":401,"msg":"not login"}""")
            val result = harness.invoke("translate", input = "private text", target = "zh-CHS")
            assertEquals(2, harness.httpRequests.size)
            assertFalse(harness.httpRequests.any { it.toString().contains("private") })
            assertTrue(result.toString().contains("接口返回错误码 401"))
            assertFalse(harness.editorCalls.any { it.first == "setComposition" || it.first == "commit" })
        }
        Harness(script).use { harness ->
            harness.httpResponse = response("not-a-valid-ciphertext")
            val result = harness.invoke("translate", input = "hello", target = "zh-CHS")
            assertTrue(result.toString().contains("接口返回格式异常"))
            assertFalse(harness.editorCalls.any { it.first == "setComposition" || it.first == "commit" })
        }
    }

    @Test
    fun olderHostWithoutSessionCookiesFailsBeforeSendingAnyRequest() = runBlocking {
        Harness(script).use { harness ->
            harness.disableSessionCookies()
            val result = harness.invoke("translate", input = "hello", target = "zh-CHS")
            assertTrue(result.toString().contains("请更新应用"))
            assertTrue(harness.httpRequests.isEmpty())
            assertFalse(harness.editorCalls.any { it.first == "setComposition" || it.first == "commit" })
        }
    }
}
