package dev.pi.ai.util

import io.ktor.client.HttpClient
import io.ktor.client.engine.js.Js

public actual fun currentTimeMillis(): Long =
    js("Date.now()").unsafeCast<Double>().toLong()

public actual fun getEnv(name: String): String? {
    val value: dynamic = js(
        "(typeof process !== 'undefined' && process && process.env) ? process.env[name] : undefined",
    )
    return if (value == null || value == undefined) null else value.toString()
}

public actual fun createDefaultHttpClient(): HttpClient = HttpClient(Js)

public actual fun formatIsoUtc(epochMillis: Long): String = formatIsoUtcCommon(epochMillis)
