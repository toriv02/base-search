plugins {
    kotlin("jvm") version "2.4.20"
    application
}

group = "org.example"
version = "1.0-SNAPSHOT"

repositories { mavenCentral() }

dependencies {
    testImplementation(kotlin("test"))
    implementation("org.duckdb:duckdb_jdbc:1.5.4.0")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

application {
    mainClass.set("search.MainKt")
    applicationDefaultJvmArgs = listOf(
        "-Xms2g",
        "-Xmx8g",
        "-XX:+UseG1GC",
        "-XX:MaxGCPauseMillis=200",
    )
}

tasks.test {
    useJUnitPlatform()
    maxHeapSize = "2g"
}


tasks.withType<JavaExec>().configureEach {
    jvmArgs(
        "-Xms2g",
        "-Xmx8g",
        "-XX:+UseG1GC",
        "-XX:MaxGCPauseMillis=200",
    )
}