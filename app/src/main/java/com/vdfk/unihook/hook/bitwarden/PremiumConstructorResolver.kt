package com.vdfk.unihook.hook.bitwarden

internal object PremiumConstructorResolver {
    const val ENVIRONMENT_TYPE = "com.bitwarden.data.repository.model.Environment"
    const val BOOLEAN_TYPE = "boolean"

    /**
     * Bitwarden's Account model declares isPremium immediately after Environment.
     * Find that boolean by structure so obfuscated names are never needed.
     */
    fun resolve(paramTypeNames: List<String>): Int? {
        if (paramTypeNames.count { it == ENVIRONMENT_TYPE } != 1) return null

        val premiumArgumentIndex = paramTypeNames.indexOf(ENVIRONMENT_TYPE) + 1
        return premiumArgumentIndex.takeIf {
            paramTypeNames.getOrNull(it) == BOOLEAN_TYPE
        }
    }
}

