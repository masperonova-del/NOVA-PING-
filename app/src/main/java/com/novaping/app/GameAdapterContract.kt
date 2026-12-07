package com.novaping.app

/**
 * Contract shared by game-specific integrations.
 *
 * V1 adapters only identify an installed game's package and attach explicit
 * user-marked session metadata. They do not infer match state or server identity.
 */
enum class GameSessionDetectionMode {
    MANUAL_MARKERS_ONLY
}

enum class GameServerIdentityStatus {
    NOT_VERIFIED
}

data class GameSessionIdentity(
    val gameId: String,
    val displayName: String,
    val packageName: String,
    val sessionId: String,
    val detectionMode: GameSessionDetectionMode,
    val serverIdentityStatus: GameServerIdentityStatus
)

interface GameAdapter {
    val profile: GameProfile
    val detectionMode: GameSessionDetectionMode
        get() = GameSessionDetectionMode.MANUAL_MARKERS_ONLY

    fun supports(packageName: String): Boolean

    fun createSessionIdentity(packageName: String, sessionId: String): GameSessionIdentity?
}

/** Declarative adapter; game-specific behavior can be added only when verified. */
class CatalogGameAdapter(
    override val profile: GameProfile
) : GameAdapter {
    override fun supports(packageName: String): Boolean =
        packageName.isNotBlank() && packageName in profile.packageNames

    override fun createSessionIdentity(
        packageName: String,
        sessionId: String
    ): GameSessionIdentity? {
        if (!supports(packageName) || sessionId.isBlank()) return null
        return GameSessionIdentity(
            gameId = profile.id,
            displayName = profile.displayName,
            packageName = packageName,
            sessionId = sessionId,
            detectionMode = detectionMode,
            serverIdentityStatus = GameServerIdentityStatus.NOT_VERIFIED
        )
    }
}

object GameAdapterRegistry {
    private val adapters: List<GameAdapter> by lazy {
        GameCatalog.profiles
            .filter { it.id != "other" && it.packageNames.isNotEmpty() }
            .map(::CatalogGameAdapter)
    }

    fun all(): List<GameAdapter> = adapters

    /** Include known games even when an OEM omits CATEGORY_GAME metadata. */
    fun isEligibleForGamePicker(packageName: String, isPlatformGameCategory: Boolean): Boolean =
        findByPackageName(packageName) != null || isPlatformGameCategory

    fun findByPackageName(packageName: String): GameAdapter? =
        adapters.firstOrNull { it.supports(packageName) }

    fun createSessionIdentity(
        packageName: String,
        sessionId: String
    ): GameSessionIdentity? =
        findByPackageName(packageName)?.createSessionIdentity(packageName, sessionId)
}
