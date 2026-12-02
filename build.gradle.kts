plugins {
    kotlin("jvm") version "1.9.24"
    application
}

repositories {
    mavenCentral()
}

dependencies {
    // Selenium управляет Chrome (аналог DrissionPage)
    implementation("org.seleniumhq.selenium:selenium-java:4.21.0")
}

kotlin {
    jvmToolchain(17)
}

application {
    mainClass.set("MainKt")
}
