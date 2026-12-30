package dev.ahnafnafee.masonprint.core

import dev.ahnafnafee.masonprint.data.model.CostCenter

internal fun defaultDepartmentCode(preferred: String?, saved: List<String>, centers: List<CostCenter>): String? {
    val unavailable = centers.filter { !it.active || !it.complete }.map { it.code }
    val available = centers.filter { it.active && it.complete }.sortedByDescending { it.granted }
    return (listOfNotNull(preferred) + saved + available.map { it.code }).firstOrNull { code ->
        code.isNotBlank() && unavailable.none { it.equals(code, ignoreCase = true) }
    }
}
