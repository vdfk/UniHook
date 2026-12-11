package com.vdfk.unihook.core

/** Selection policy is independent from the dialog, so a single detail target stays locked. */
data class RestartSelection(val targets: List<String>, val fromDetail: Boolean, val selected: Set<String>) {
    val locked: Boolean get() = fromDetail && targets.size == 1
    fun toggle(target: String) = when {
        target !in targets || locked -> this
        target in selected -> copy(selected = selected - target)
        else -> copy(selected = selected + target)
    }
    companion object {
        fun create(targets: List<String>, fromDetail: Boolean) = RestartSelection(
            targets.distinct(), fromDetail,
            if (fromDetail && targets.distinct().size == 1) targets.toSet() else emptySet(),
        )
    }
}
