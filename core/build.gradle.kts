plugins {
    `java-library`
    kotlin("jvm")
    kotlin("plugin.serialization")
}

repositories {
    mavenCentral()
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    jvmToolchain(17)
}

// Pure JVM core: domain models, data parsers/writers, project store, ECU SPI contracts,
// ServiceLoader registry, and shared Bosch control-law helpers.
// Strictly NO Compose / Skiko / UI dependencies and NO concrete :ecu-* dependencies.
dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.1")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
    api("org.apache.commons:commons-math3:3.6.1")
    api("org.apache.commons:commons-csv:1.8")

    implementation("org.graalvm.js:js:22.3.4")
    implementation("org.graalvm.js:js-scriptengine:22.3.4")
    implementation("org.jdom:jdom2:2.0.6.1")
    implementation("com.fazecast:jSerialComm:2.10.4")
    api("net.java.dev.jna:jna:5.15.0")
}
