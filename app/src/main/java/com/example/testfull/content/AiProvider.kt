package com.example.testfull.content

import android.content.Context
import com.example.testfull.BuildConfig
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Multi-provider AI data layer (P3). All providers are OpenAI-compatible:
 * POST {baseUrl}/chat/completions with Bearer auth and `response_format: json_object`,
 * matching the wire format implemented in [postChatCompletionOnce].
 *
 * Provider list and per-provider keys/models are persisted in SharedPreferences so P5's
 * settings UI can switch providers and edit models without touching BuildConfig.
 */
internal data class AiEndpoint(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
)

/** Descriptor for a built-in AI provider. */
internal data class AiProviderDescriptor(
    val id: String,
    val displayName: String,
    val baseUrl: String,
    val defaultModels: List<String>,
    val isLocal: Boolean = false,
)

/**
 * The built-in provider registry. The "local" entry is special: its baseUrl and model list
 * come from BuildConfig (local.properties ai.api.base / ai.api.models) so the existing
 * local-relay path keeps working unchanged. Cloud providers hardcode their baseUrl and a
 * sensible default model list here; both can be overridden per-provider from SharedPreferences.
 */
internal object AiProviderRegistry {
    private const val PREFS_NAME = "ai_provider_prefs"
    private const val KEY_SELECTED_PROVIDER = "selected_provider"
    private fun keyForKey(providerId: String) = "key_$providerId"
    private fun keyForModel(providerId: String) = "model_$providerId"

    /**
     * The local relay's model list — split from BuildConfig.AI_API_MODELS (comma-separated)
     * exactly as defined in app/build.gradle.kts. Stored as a List so the P5 settings UI
     * can offer each one as a selectable chip, mirroring the existing Arrange panel chips.
     */
    val localModels: List<String> =
        BuildConfig.AI_API_MODELS
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    val providers: List<AiProviderDescriptor> = listOf(
        AiProviderDescriptor(
            id = "doubao",
            displayName = "豆包",
            baseUrl = "https://ark.cn-beijing.volces.com/api/v3",
            // Extensible: user may fill an ep- endpoint ID in settings later.
            defaultModels = listOf("doubao-seed-2-1-pro-260915"),
        ),
        AiProviderDescriptor(
            id = "deepseek",
            displayName = "DeepSeek",
            baseUrl = "https://api.deepseek.com",
            defaultModels = listOf("deepseek-v4-pro", "deepseek-v4-flash"),
        ),
        AiProviderDescriptor(
            id = "qwen",
            displayName = "通义千问",
            // baseUrl MUST include /compatible-mode/v1 for OpenAI-compatible responses.
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            defaultModels = listOf("qwen3.8-max"),
        ),
        AiProviderDescriptor(
            id = "moonshot",
            displayName = "Kimi",
            baseUrl = "https://api.moonshot.cn/v1",
            defaultModels = listOf("kimi-k3"),
        ),
        AiProviderDescriptor(
            id = "glm",
            displayName = "智谱 GLM",
            baseUrl = "https://open.bigmodel.cn/api/paas/v4",
            defaultModels = listOf("GLM-5.3"),
        ),
        AiProviderDescriptor(
            id = "local",
            displayName = "本地中转",
            baseUrl = BuildConfig.AI_API_BASE,
            defaultModels = localModels,
            isLocal = true,
        ),
    )

    /** Looks up a provider descriptor by id; returns null when not registered. */
    fun byId(id: String): AiProviderDescriptor? = providers.firstOrNull { it.id == id }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * Resolves the concrete [AiEndpoint] for a provider + model pair:
     * - baseUrl = the provider's baseUrl (for local, BuildConfig.AI_API_BASE).
     * - apiKey = the per-provider override from SharedPreferences; when empty, the local
     *   provider falls back to BuildConfig.AI_API_KEY, and cloud providers get an empty
     *   key (caller must surface "未配置" before sending the request).
     * - model = the passed [model] (caller resolves via [selectedModel]).
     */
    fun resolveAiEndpoint(context: Context, providerId: String, model: String): AiEndpoint {
        val provider = byId(providerId) ?: byId(DEFAULT_PROVIDER_ID)!!
        val savedKey = prefs(context).getString(keyForKey(provider.id), "") ?: ""
        val apiKey = when {
            savedKey.isNotEmpty() -> savedKey
            provider.isLocal -> BuildConfig.AI_API_KEY
            else -> ""
        }
        return AiEndpoint(
            baseUrl = provider.baseUrl,
            apiKey = apiKey,
            model = model,
        )
    }

    /** Current selected provider id, defaulting to "local" until P5 sets one. */
    fun selectedProviderId(context: Context): String =
        prefs(context).getString(KEY_SELECTED_PROVIDER, DEFAULT_PROVIDER_ID)
            ?: DEFAULT_PROVIDER_ID

    /**
     * Current model for [providerId]: the per-provider override from prefs if set, otherwise
     * the provider's first default model. Never empty when the provider is registered.
     */
    fun selectedModel(context: Context, providerId: String): String {
        val provider = byId(providerId) ?: byId(DEFAULT_PROVIDER_ID)!!
        val override = prefs(context).getString(keyForModel(provider.id), null)
        return when {
            !override.isNullOrEmpty() -> override
            provider.defaultModels.isNotEmpty() -> provider.defaultModels.first()
            else -> ""
        }
    }

    /** Per-provider API key persistence (P5 settings UI calls this). */
    fun saveKey(context: Context, providerId: String, key: String) {
        prefs(context).edit().putString(keyForKey(providerId), key).apply()
    }

    /** Persist the current provider selection. */
    fun saveProvider(context: Context, providerId: String) {
        prefs(context).edit().putString(KEY_SELECTED_PROVIDER, providerId).apply()
    }

    /** Persist a per-provider model override (P5 settings UI calls this). */
    fun saveModel(context: Context, providerId: String, model: String) {
        prefs(context).edit().putString(keyForModel(providerId), model).apply()
    }

    /** Returns the per-provider saved API key, or "" when none (P5 settings UI calls this). */
    fun savedKey(context: Context, providerId: String): String =
        prefs(context).getString(keyForKey(providerId), "") ?: ""

    /** Clears the per-provider saved API key (P5 settings UI calls this). */
    fun clearKey(context: Context, providerId: String) {
        prefs(context).edit().remove(keyForKey(providerId)).apply()
    }

    /**
     * Lightweight connectivity probe for the P5 settings UI. Sends a minimal chat
     * completion with a "ping" message and only inspects the HTTP status code; it does
     * NOT parse the response body or run the layout pipeline, so it stays fast (15s
     * connect/read timeouts) and independent of requestAiLayout/postChatCompletionOnce
     * (which carry the 300s read timeout and layout JSON parsing).
     *
     * Returns a readable Chinese status string for the UI:
     *  - "未配置 API 密钥" when the provider has no key (no request is sent)
     *  - "连接成功（HTTP 200）" on HTTP 200
     *  - "失败：HTTP <code>" on any other HTTP status
     *  - "失败：<异常摘要>" on network/IO errors (truncated to 60 chars)
     */
    suspend fun testAiEndpoint(context: Context, providerId: String): String =
        withContext(Dispatchers.IO) {
            val endpoint =
                resolveAiEndpoint(context, providerId, selectedModel(context, providerId))
            if (endpoint.apiKey.isEmpty()) return@withContext "未配置 API 密钥"
            val url = URL(endpoint.baseUrl + "/chat/completions")
            val connection = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 15_000
                requestMethod = "POST"
                setRequestProperty("Authorization", "Bearer ${endpoint.apiKey}")
                setRequestProperty("Content-Type", "application/json")
                doOutput = true
            }
            try {
                connection.outputStream.use { os ->
                    val body =
                        "{\"model\":\"${endpoint.model}\"," +
                            "\"messages\":[{\"role\":\"user\",\"content\":\"ping\"}]}"
                    os.write(body.toByteArray(Charsets.UTF_8))
                }
                val code = connection.responseCode
                if (code == 200) "连接成功（HTTP 200）" else "失败：HTTP $code"
            } catch (error: Exception) {
                val summary = (error.message ?: error::class.java.simpleName).toString()
                val truncated = if (summary.length > 60) summary.take(60) else summary
                "失败：$truncated"
            } finally {
                connection.disconnect()
            }
        }

    private const val DEFAULT_PROVIDER_ID = "local"
}
