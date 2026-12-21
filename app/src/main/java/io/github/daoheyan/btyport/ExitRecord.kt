package io.github.daoheyan.btyport

/** App shutdown and platform resource release are independent facts. */
internal data class ExitRecord(
    val appShutdown: AppShutdown,
    val platformRelease: PlatformRelease,
) {
    enum class AppShutdown { INCOMPLETE, ORDERLY }
    enum class PlatformRelease { UNKNOWN, RELEASED }

    companion object {
        val active = ExitRecord(AppShutdown.INCOMPLETE, PlatformRelease.UNKNOWN)

        fun restore(appShutdown: String?, platformRelease: String?, legacyClean: Boolean?): ExitRecord {
            if (appShutdown != null || platformRelease != null) {
                val app = AppShutdown.entries.firstOrNull { it.name == appShutdown } ?: AppShutdown.INCOMPLETE
                val platform = PlatformRelease.entries.firstOrNull { it.name == platformRelease }
                    ?: PlatformRelease.UNKNOWN
                return ExitRecord(app, platform)
            }
            // The old Boolean did not distinguish API acceptance from platform completion.
            return when (legacyClean) {
                true -> ExitRecord(AppShutdown.ORDERLY, PlatformRelease.UNKNOWN)
                false -> active
                null -> ExitRecord(AppShutdown.ORDERLY, PlatformRelease.RELEASED) // No previous session.
            }
        }
    }
}

/** A late service cleanup cannot overwrite the marker of a new session or a crash. */
internal class ExitRecordOwner {
    private var generation = 0L

    fun beginRunning(): Long = ++generation
    fun interrupt() { generation++ }
    fun isCurrent(owner: Long): Boolean = generation == owner
    fun finishOrderly(owner: Long, platformReleased: Boolean): ExitRecord? {
        if (generation != owner) return null
        return ExitRecord(
            ExitRecord.AppShutdown.ORDERLY,
            if (platformReleased) ExitRecord.PlatformRelease.RELEASED else ExitRecord.PlatformRelease.UNKNOWN,
        )
    }
}
