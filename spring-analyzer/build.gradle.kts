// Real classpath for analyzer integration fixtures. These JARs never ship with the CLI.
val springFixtures by configurations.creating {
    isTransitive = false
}
dependencies {
    listOf("spring-web","spring-context","spring-core","spring-tx","spring-beans").forEach {
        add(springFixtures.name,"org.springframework:$it:6.2.19")
    }
    listOf("spring-data-jpa","spring-data-commons").forEach {
        add(springFixtures.name,"org.springframework.data:$it:3.5.13")
    }
}
tasks.withType<Test>().configureEach {
    inputs.files(springFixtures)
    doFirst { systemProperty("fixture.classpath", springFixtures.asPath) }
}
