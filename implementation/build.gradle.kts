plugins {
    base
}

tasks.assemble {
    dependsOn(":sarga-ide-plugin:assemble", ":sarga-catalogue-generator:assemble")
}

tasks.check {
    dependsOn(":sarga-ide-plugin:check", ":sarga-catalogue-generator:check")
}
