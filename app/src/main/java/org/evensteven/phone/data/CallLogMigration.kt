package org.evensteven.phone.data

/** Each key upgrades that version to the next. Version 1 is the original schema. */
internal fun migrateCallLog(
    oldVersion: Int,
    newVersion: Int,
    steps: Map<Int, List<String>> = emptyMap(),
    execute: (String) -> Unit
) {
    require(oldVersion >= 1 && newVersion >= oldVersion)
    val statements = (oldVersion until newVersion).flatMap { version ->
        steps[version]?.takeIf { it.isNotEmpty() }
            ?: error("Missing call log migration from $version to ${version + 1}")
    }
    statements.forEach(execute)
}
