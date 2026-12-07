package com.espressonotify.android.attest

import android.content.Context
import com.google.firebase.FirebaseApp
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.StandardIntegrityException
import com.google.android.play.core.integrity.StandardIntegrityManager
import com.google.android.play.core.integrity.model.StandardIntegrityErrorCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.tasks.await

/**
 * The [IntegrityTokenSource] of production: the Play Integrity standard API of Google Play. It holds no logic of the SDK, only
 * the translation of Google's calls and error codes, so the rest is tested against a fake.
 */
internal class GoogleIntegrityTokenSource(context: Context) : IntegrityTokenSource {

    private val appContext = context.applicationContext

    override suspend fun prepare(cloudProjectNumber: Long): IntegrityTokenSource.TokenProvider = translating {
        val provider = IntegrityManagerFactory.createStandard(appContext)
            .prepareIntegrityToken(
                StandardIntegrityManager.PrepareIntegrityTokenRequest.builder().setCloudProjectNumber(cloudProjectNumber).build(),
            )
            .await()
        object : IntegrityTokenSource.TokenProvider {
            override suspend fun token(requestHash: String): String = translating {
                provider.request(StandardIntegrityManager.StandardIntegrityTokenRequest.builder().setRequestHash(requestHash).build())
                    .await()
                    .token()
            }
        }
    }

    private suspend fun <T> translating(block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: IntegrityException) {
        throw e
    } catch (e: StandardIntegrityException) {
        throw IntegrityException(failureOf(e.errorCode), e.errorCode.toString(), e)
    } catch (e: Exception) {
        // Anything else (Play services missing, a service that cannot be bound) means Google Play cannot answer now.
        throw IntegrityException(IntegrityFailure.UNAVAILABLE, e.javaClass.simpleName, e)
    }

    private fun failureOf(code: Int): IntegrityFailure = when (code) {
        StandardIntegrityErrorCode.CLOUD_PROJECT_NUMBER_IS_INVALID -> IntegrityFailure.CLOUD_PROJECT_INVALID
        StandardIntegrityErrorCode.INTEGRITY_TOKEN_PROVIDER_INVALID -> IntegrityFailure.PROVIDER_INVALID
        else -> IntegrityFailure.UNAVAILABLE
    }
}

/**
 * The Google Cloud project number the app is linked to for Play Integrity: the number of its Firebase project (the FCM sender id),
 * which is the project whose service account the backend decodes the token with. Null when Firebase is not set up in the app or
 * the sender id is not a number.
 */
internal fun firebaseProjectNumber(): Long? = try {
    FirebaseApp.getInstance().options.gcmSenderId?.toLongOrNull()
} catch (e: IllegalStateException) {
    null
}
