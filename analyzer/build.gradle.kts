plugins {
    alias(libs.plugins.kotlinJvm)
    application
}

kotlin {
    jvmToolchain(21)
}

application {
    applicationName = "inspektor-analyzer"
    mainClass.set("dev.brahmkshatriya.inspektor.MainKt")
}

dependencies {
    implementation(libs.kotlin.compiler.embeddable)
    implementation(libs.kotlin.reflect)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.jetbrains.annotations)
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}
