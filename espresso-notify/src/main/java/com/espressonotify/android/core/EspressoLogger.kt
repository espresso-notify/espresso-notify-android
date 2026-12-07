package com.espressonotify.android.core

import android.util.Log
import com.espressonotify.android.transport.EspressoHttpException

/**
 * SDK-internal logger gated by the configured [LogLevel] (SH-15 / #890).
 *
 * All SDK-internal log output goes through [EspressoLogger.log]. When the configured log level
 * is [LogLevel.NONE] (the app asked for silence; the default is [LogLevel.ERROR]), all calls are silent — nothing is written to
 * `android.util.Log`, preventing any accidental token/secret leaking in production builds.
 *
 * ### Usage
 * ```kotlin
 * // From SDK internals (read the configured level from EspressoNotify.config):
 * EspressoLogger.log(LogLevel.ERROR, "Espresso", "registration failed", configuredLevel)
 *
 * // Convenience: read level from EspressoNotify.config automatically
 * EspressoLogger.sdkLog(LogLevel.DEBUG, "MyTag", "debug message")
 * ```
 *
 * ### Level ordering
 * `NONE < ERROR < WARN < INFO < VERBOSE` — higher verbosity includes lower-verbosity levels.
 * A message at level `ERROR` is emitted when the configured level is `ERROR`, `WARN`, `INFO`,
 * or `VERBOSE` — but NOT when it is `NONE`.
 *
 * ### D18 — never throws
 * All methods in this object are wrapped in try/catch so that a logging call can never crash
 * the host app, even if `android.util.Log` is unavailable or throws.
 */
internal object EspressoLogger {

    /**
     * Logs [message] under [tag] at [messageLevel] if [configuredLevel] permits.
     *
     * The configured level is passed explicitly (rather than read from [EspressoNotify.config]) so
     * that this function is usable before [EspressoNotify.initialize] completes, and so that unit
     * tests can provide an arbitrary configured level without touching global SDK state.
     *
     * @param messageLevel  Severity of this message.
     * @param tag           Log tag (e.g. `"Espresso"`).
     * @param message       Human-readable log message. Must never contain secrets (tokens,
     *                      signing_secret) — caller's responsibility.
     * @param configuredLevel The SDK's active [LogLevel]. When [LogLevel.NONE], all output is
     *                        suppressed regardless of [messageLevel].
     */
    fun log(messageLevel: LogLevel, tag: String, message: String, configuredLevel: LogLevel) {
        try {
            if (configuredLevel == LogLevel.NONE) return
            if (!shouldLog(messageLevel, configuredLevel)) return

            when (messageLevel) {
                LogLevel.ERROR   -> Log.e(tag, message)
                LogLevel.WARN    -> Log.w(tag, message)
                LogLevel.INFO    -> Log.i(tag, message)
                LogLevel.VERBOSE -> Log.v(tag, message)
                LogLevel.NONE    -> { /* unreachable — gated above */ }
            }
        } catch (_: Throwable) {
            // D18: never throw from a logging call
        }
    }

    /**
     * Convenience overload that reads the configured level from [EspressoNotify.config].
     *
     * Safe to call at any time — when [EspressoNotify.config] is `null` (not yet initialized),
     * [LogLevel.NONE] is used, so the call is a no-op.
     */
    fun sdkLog(messageLevel: LogLevel, tag: String, message: String) {
        log(messageLevel, tag, message, EspressoNotify.config?.logLevel ?: LogLevel.NONE)
    }

    /**
     * What a log line may say about a failure: its class, and for an HTTP error its status and code. Never its message or its
     * stack, which can quote the body of an answer, a token or an identifier (AD-191).
     */
    fun describe(t: Throwable): String {
        val name = t.javaClass.simpleName.ifEmpty { t.javaClass.name }
        if (t is EspressoHttpException) {
            val code = t.code?.takeIf { SAFE_CODE.matches(it) }
            return "$name status=${t.status}" + (if (code != null) " code=$code" else "")
        }
        return name
    }

    /**
     * Logs [t] at ERROR (its class only, see [describe]) and then hands it to the host's [callback], which sees the whole
     * throwable. Every place that used to call the host's `onError` directly calls this, so an error is both logged at the
     * configured level and reported once.
     */
    fun reportError(tag: String, t: Throwable, callback: ((Throwable) -> Unit)?) {
        sdkLog(LogLevel.ERROR, tag, "error: ${describe(t)}")
        callback?.invoke(t)
    }

    private val SAFE_CODE = Regex("[a-z0-9_]{1,64}")

    /**
     * Returns `true` when [messageLevel] is at or below [configuredLevel] in verbosity order.
     *
     * Verbosity order (ascending): `ERROR < WARN < INFO < VERBOSE`.
     * `NONE` is excluded — callers must check for it before calling this.
     */
    private fun shouldLog(messageLevel: LogLevel, configuredLevel: LogLevel): Boolean {
        val levels = listOf(LogLevel.ERROR, LogLevel.WARN, LogLevel.INFO, LogLevel.VERBOSE)
        val msgIdx  = levels.indexOf(messageLevel)
        val cfgIdx  = levels.indexOf(configuredLevel)
        return msgIdx in 0..cfgIdx
    }
}
