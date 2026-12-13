package com.rtvance.lockdownlauncher

import android.content.Context
import com.google.mediapipe.tasks.components.containers.Embedding
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.text.textembedder.TextEmbedder

/**
 * On-device meaning comparison for the weekly rules reading: Google's Universal Sentence Encoder
 * (≈6 MB model in assets, runs offline through MediaPipe, no network, not an LLM). Turns each
 * sentence into a vector and compares them by cosine similarity, so "I will not send excessive
 * messages" lands close to "Do not spam messages." even though no words match.
 *
 * Embeddings are cached per sentence — the rules are embedded once up front ([warm]) so judging a
 * spoken attempt only costs one new embedding. Blocking: call from a background thread. Create
 * with [create], which returns null (never throws) if the model can't load, in which case callers
 * fall back to the word match alone.
 */
class SentenceEmbedder private constructor(private val embedder: TextEmbedder) : SentenceSimilarity, AutoCloseable {
    private val cache = HashMap<String, Embedding>()

    @Synchronized
    private fun embed(text: String): Embedding =
        cache.getOrPut(text) { embedder.embed(text).embeddingResult().embeddings()[0] }

    override fun similarity(a: String, b: String): Double =
        TextEmbedder.cosineSimilarity(embed(a), embed(b))

    /** Pre-computes embeddings for [sentences] so later comparisons are fast. */
    fun warm(sentences: Collection<String>) {
        sentences.forEach { embed(it) }
    }

    @Synchronized
    override fun close() {
        cache.clear()
        embedder.close()
    }

    companion object {
        private const val MODEL_ASSET = "universal_sentence_encoder.tflite"

        fun create(context: Context): SentenceEmbedder? = try {
            val options = TextEmbedder.TextEmbedderOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath(MODEL_ASSET).build())
                .build()
            SentenceEmbedder(TextEmbedder.createFromOptions(context.applicationContext, options))
        } catch (t: Throwable) {
            AppLog.w(context, "SentenceEmbedder", "Could not load the meaning model; word match only", t)
            null
        }
    }
}
