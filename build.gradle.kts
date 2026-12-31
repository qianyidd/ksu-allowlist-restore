plugins {
    alias(libs.plugins.agp.app) apply false
}

tasks.register("clean", Delete::class) {
    delete(rootProject.layout.buildDirectory)
}
