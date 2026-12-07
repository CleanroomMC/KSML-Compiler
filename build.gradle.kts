plugins {
    id("java")
    id("maven-publish")
    antlr
    id("com.gradleup.shadow") version "8.3.0"
}

group = "com.cleanroommc.ksmlc"
version = "1.0.0"

repositories {
    mavenCentral()
    maven { url = uri("https://jitpack.io") }
}

dependencies {
    implementation("org.jspecify:jspecify:1.0.0")

    implementation("org.antlr:antlr4-runtime:4.5")
    antlr("org.antlr:antlr4:4.5")

    implementation("org.anarres:jcpp:1.4.14")
    implementation("com.github.ChAoSUnItY:Nenggao:1.4.3")

    testImplementation(platform("org.junit:junit-bom:5.10.0"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.generateGrammarSource {
    inputs.property("grammarContents", provider {
        fileTree("src/main/antlr").matching { include("*.g4") }.files
            .sortedBy { it.name }.map { it.readText() }
    })

    arguments.addAll(
        listOf("-visitor", "-package", "com.cleanroommc.ksmlc.glsl.grammar")
    )

    outputDirectory = file(
        "build/generated-src/antlr/main/com/cleanroommc/ksmlc/glsl/grammar/"
    )
}

tasks.test {
    useJUnitPlatform()
}

tasks.jar {
    archiveClassifier.set("slim")
}

tasks.shadowJar {
    archiveClassifier.set("")

    isEnableRelocation = true
    relocationPrefix = "com.cleanroommc.ksmlc.internal"

    mergeServiceFiles()

    exclude("META-INF/*.SF")
    exclude("META-INF/*.DSA")
    exclude("META-INF/*.RSA")
    exclude("META-INF/INDEX.LIST")
    exclude("module-info.class")
    exclude("META-INF/versions/**/module-info.class")
}

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            groupId = project.group.toString()
            artifactId = "ksmlc"
            version = project.version.toString()

            artifact(tasks.shadowJar)
        }
    }

    repositories {
        maven {
            name = "Cleanroom"
            url = uri("https://repo.cleanroommc.com/releases")

            credentials {
                username = System.getenv("MAVEN_NAME")
                password = System.getenv("MAVEN_PASSWORD")
            }
        }
    }
}
