/*
 *
 * ******************************************************************
 * *  *  * LiteRtEngineFactory.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.service

import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig

/**
 * Factory seam for creating LiteRT-LM [Engine] instances.
 *
 * Production uses `LiteRtEngineFactory { Engine(it) }`. Unit tests inject a fake that returns
 * mocked Engines, so GPU→CPU fallback and Conversation-before-Engine teardown can be verified
 * without loading a real multi-GB `.litertlm` file or any native GPU driver.
 */
fun interface LiteRtEngineFactory {
    fun create(config: EngineConfig): Engine
}

/** Production factory that constructs the real native [Engine]. */
val DefaultLiteRtEngineFactory = LiteRtEngineFactory { config -> Engine(config) }
