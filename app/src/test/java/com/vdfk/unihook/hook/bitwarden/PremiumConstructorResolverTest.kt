package com.vdfk.unihook.hook.bitwarden

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PremiumConstructorResolverTest {
    @Test
    fun resolvesBooleanImmediatelyAfterEnvironment() {
        val parameterTypes = listOf(
            "java.lang.String",
            "java.lang.String",
            "java.lang.String",
            "java.lang.String",
            PremiumConstructorResolver.ENVIRONMENT_TYPE,
            PremiumConstructorResolver.BOOLEAN_TYPE,
            PremiumConstructorResolver.BOOLEAN_TYPE,
            "java.time.Instant",
        )

        assertEquals(5, PremiumConstructorResolver.resolve(parameterTypes))
    }

    @Test
    fun rejectsMissingEnvironment() {
        val parameterTypes = listOf(
            "java.lang.String",
            PremiumConstructorResolver.BOOLEAN_TYPE,
        )

        assertNull(PremiumConstructorResolver.resolve(parameterTypes))
    }

    @Test
    fun rejectsNonBooleanAfterEnvironment() {
        val parameterTypes = listOf(
            PremiumConstructorResolver.ENVIRONMENT_TYPE,
            "java.lang.String",
        )

        assertNull(PremiumConstructorResolver.resolve(parameterTypes))
    }

    @Test
    fun rejectsMultipleEnvironmentParameters() {
        val parameterTypes = listOf(
            PremiumConstructorResolver.ENVIRONMENT_TYPE,
            PremiumConstructorResolver.BOOLEAN_TYPE,
            PremiumConstructorResolver.ENVIRONMENT_TYPE,
            PremiumConstructorResolver.BOOLEAN_TYPE,
        )

        assertNull(PremiumConstructorResolver.resolve(parameterTypes))
    }
}

