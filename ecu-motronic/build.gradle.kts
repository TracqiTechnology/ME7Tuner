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

// Isolated Bosch Motronic 3.8x–5.9x plug-in module (depends ONLY on :core; zero UI/Compose or sibling ECU deps).
dependencies {
    implementation(project(":core"))
}
