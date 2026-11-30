plugins {
    `kotlin-dsl`
}

repositories {
    gradlePluginPortal()
}

dependencies {
    implementation(gradleApi())
    implementation(libs.plugin.paperweight)
    implementation(libs.plugin.shadow)
    implementation(libs.plugin.pluginyml)
    implementation(libs.plugin.runtask)
}
