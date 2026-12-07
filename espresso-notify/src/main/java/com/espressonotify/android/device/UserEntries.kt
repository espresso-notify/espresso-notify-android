package com.espressonotify.android.device

/**
 * What is still pending of the user the device has when it switches to another one (NPA-58, Q12 as amended by AD-299 and AD-300).
 * The SDK's own implementation is [com.espressonotify.android.events.QueuedUserEntries].
 */
internal fun interface UserEntries {

    /**
     * Starts a switch: waits for the writes and sends already asked, records in memory the entries that are pending now (they are
     * the previous user's) and holds every other send until [Switching.end].
     */
    suspend fun begin(): Switching

    /** One switch under way. */
    interface Switching {
        /** One attempt to send the recorded entries, while the token is still the previous user's. */
        suspend fun flush()

        /** Deletes every recorded entry that is still pending. Entries created after the switch started are kept. */
        fun discard()

        /** Ends the switch: sends resume. */
        fun end()
    }

    companion object {
        /** Nothing is ever pending. */
        val None: UserEntries = UserEntries {
            object : Switching {
                override suspend fun flush() = Unit
                override fun discard() = Unit
                override fun end() = Unit
            }
        }
    }
}
