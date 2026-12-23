plugins { java }
repositories { mavenCentral() }
dependencies {
    implementation("org.springframework:spring-web:6.2.19")
    implementation("org.springframework.data:spring-data-jpa:3.5.13")
    implementation("jakarta.persistence:jakarta.persistence-api:3.1.0")
    testImplementation("org.mockito:mockito-core:5.18.0")
    testImplementation(platform("org.junit:junit-bom:5.12.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
tasks.test { useJUnitPlatform() }
tasks.compileJava { options.release.set(21) }
tasks.compileTestJava { options.release.set(21) }
