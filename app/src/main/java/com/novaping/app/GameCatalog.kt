package com.novaping.app

enum class ServerEvidence {
    NOT_VERIFIED,
    VERIFIED_PUBLIC_METADATA,
    VERIFIED_MEASURABLE_ENDPOINT
}

data class GameProfile(
    val id: String,
    val displayName: String,
    val serverEvidence: ServerEvidence,
    val note: String,
    val packageNames: Set<String> = emptySet()
)

object GameCatalog {
    val profiles = listOf(
        GameProfile(
            "codm", "Call of Duty: Mobile", ServerEvidence.NOT_VERIFIED,
            "Les destinations de match ne sont pas encore vérifiées. Aucun ping de serveur de partie n'est annoncé.",
            setOf("com.activision.callofduty.shooter")
        ),
        GameProfile(
            "pubg", "PUBG Mobile", ServerEvidence.NOT_VERIFIED,
            "Les destinations de match ne sont pas encore vérifiées. Aucun ping de serveur de partie n'est annoncé.",
            setOf("com.tencent.ig", "com.pubg.imobile")
        ),
        GameProfile(
            "freefire", "Free Fire", ServerEvidence.NOT_VERIFIED,
            "Les destinations de match ne sont pas encore vérifiées. Aucun ping de serveur de partie n'est annoncé.",
            setOf("com.dts.freefireth", "com.dts.freefiremax")
        ),
        GameProfile(
            "mobilelegends", "Mobile Legends: Bang Bang", ServerEvidence.NOT_VERIFIED,
            "Les destinations de match ne sont pas encore vérifiées. Aucun ping de serveur de partie n'est annoncé.",
            setOf("com.mobile.legends")
        ),
        GameProfile(
            "other", "Autre jeu", ServerEvidence.NOT_VERIFIED,
            "Aucune destination spécifique au jeu n'est configurée."
        )
    )

    fun findByDisplayName(name: String): GameProfile =
        profiles.firstOrNull { it.displayName == name } ?: profiles.last()

    /** Resolve a selected Android application without guessing unknown packages. */
    fun findByPackageName(packageName: String): GameProfile {
        if (packageName.isBlank()) return profiles.last()
        return profiles.firstOrNull { packageName in it.packageNames } ?: profiles.last()
    }
}
