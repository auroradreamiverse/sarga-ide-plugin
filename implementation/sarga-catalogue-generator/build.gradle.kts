plugins {
    base
}

val modulePaths = childProjects.values.map { it.path }

tasks.assemble {
    dependsOn(modulePaths.map { "$it:assemble" })
}

tasks.check {
    dependsOn(modulePaths.map { "$it:check" })
}
