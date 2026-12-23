plugins { base }
allprojects {
    group = "dev.cortex"
    version = "0.3.0-alpha.1"
    repositories { mavenCentral() }
}
subprojects {
    apply(plugin = "java-library")
    extensions.configure<JavaPluginExtension> {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.release.set(21)
    }
    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        testLogging { events("failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    }
    dependencies {
        if (project.name != "model") add("api", project(":model"))
        add("testImplementation", platform("org.junit:junit-bom:5.12.2"))
        add("testImplementation", "org.junit.jupiter:junit-jupiter")
        add("testRuntimeOnly", "org.junit.platform:junit-platform-launcher")
    }
}
project(":spring-analyzer") {
    dependencies { add("implementation", project(":java-analyzer")) }
}
listOf("engine","sqlite-store","launcher").forEach { name ->
    project(":$name") {
        dependencies { add("implementation", "com.fasterxml.jackson.core:jackson-databind:2.18.4") }
    }
}
project(":engine") {
    dependencies { add("implementation", "com.knuddels:jtokkit:1.1.0") }
}
project(":sqlite-store") {
    dependencies {
        add("implementation", "org.xerial:sqlite-jdbc:3.49.1.0")
        add("runtimeOnly","org.slf4j:slf4j-nop:2.0.17")
    }
}
project(":launcher") {
    apply(plugin = "application")
    extensions.configure<JavaApplication> {
        mainClass.set("dev.cortex.app.Main")
        applicationName = "cortex"
        applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
    }
    dependencies {
        listOf("engine", "spring-analyzer", "sqlite-store", "semantic").forEach { add("implementation", project(":$it")) }
        add("implementation","org.eclipse.jgit:org.eclipse.jgit:7.2.0.202503040940-r")
    }
}
