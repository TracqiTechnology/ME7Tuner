plugins {
    kotlin("jvm")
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

// Isolated Bosch MED17.x / DS1 plug-in module (depends ONLY on :core; zero UI/Compose or sibling ECU deps).
dependencies {
    implementation(project(":core"))
}
