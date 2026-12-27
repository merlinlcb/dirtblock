plugins {
    java
    id("com.google.protobuf") version "0.10.1"
    id("com.gradleup.shadow") version "9.6.1"
}

group = "com.merlinlcb"
version = "0.1.0"

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

val protobufVersion = "4.37.1"

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.3.build.278-stable")
    // Bundled and renamed: Paper carries its own older protobuf, which would win otherwise.
    implementation("com.google.protobuf:protobuf-java:$protobufVersion")
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(25))
}

sourceSets {
    main {
        proto { srcDir("../proto") }
    }
}

protobuf {
    protoc { artifact = "com.google.protobuf:protoc:$protobufVersion" }
}

tasks.processResources {
    filesMatching("plugin.yml") {
        expand("version" to project.version)
    }
}

tasks.shadowJar {
    archiveClassifier.set("")
    relocate("com.google.protobuf", "com.merlinlcb.dirtblock.lib.protobuf")
    minimize()
    exclude("google/protobuf/**")
}

tasks.jar { enabled = false }
tasks.assemble { dependsOn(tasks.shadowJar) }
