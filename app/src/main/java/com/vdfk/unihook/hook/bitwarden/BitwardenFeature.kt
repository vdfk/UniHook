package com.vdfk.unihook.hook.bitwarden

import com.vdfk.unihook.hook.core.DexQueries
import com.vdfk.unihook.hook.core.HookInstaller
import com.vdfk.unihook.hook.core.HookLogger
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Constructor
import java.lang.reflect.Modifier
import org.luckypray.dexkit.query.FindClass
import org.luckypray.dexkit.query.matchers.ClassMatcher

internal object BitwardenFeature {
    private val markers = listOf("Account(userId=", ", isPremium=", ", isPremiumFromSelf=")
    private data class Target(val constructor: Constructor<*>, val argumentIndex: Int)

    fun install(installer: HookInstaller, logger: HookLogger, loader: ClassLoader) {
        val target = DexQueries.unique(loader, emptyList(), { bridge ->
            val classes = bridge.findClass(FindClass.create().matcher(
                ClassMatcher.create().modifiers(Modifier.PUBLIC or Modifier.FINAL)
                    .superClass("java.lang.Object").usingEqStrings(markers.first()),
            )).filter { candidate -> candidate.methods.any { markers.all(it.usingStrings::contains) } }
            if (classes.size > 1) throw DexQueries.AmbiguousTarget(classes.size)
            classes.flatMap { candidate ->
                candidate.methods.filter { it.isConstructor }.mapNotNull { constructor ->
                    PremiumConstructorResolver.resolve(constructor.paramTypeNames)?.let { index ->
                        Target(constructor.getConstructorInstance(loader), index)
                    }
                }
            }
        }, logger)
        installer.install("bitwarden-premium", target.constructor, XposedInterface.PRIORITY_DEFAULT) { chain ->
            val arguments = chain.args.toTypedArray()
            arguments[target.argumentIndex] = true
            chain.proceed(arguments)
        }
        logger.info("Account constructor premium argument=${target.argumentIndex}")
    }
}
