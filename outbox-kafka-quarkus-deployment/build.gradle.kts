plugins {
    id("java")
}

val quarkusVersion = rootProject.extra["quarkusVersion"]

dependencies {
    // Override Jackson 2.22.1 brought in by strimzi-test-container via quarkus-kafka-client-deployment.
    // Jackson 2.22.3 fixes GHSA-p6pp-m3f8-5c89 and GHSA-7hhh-6rmp-j9qf.
    implementation(platform("com.fasterxml.jackson:jackson-bom:2.23.0"))
    implementation(platform("io.quarkus:quarkus-bom:$quarkusVersion"))
    implementation("io.quarkus:quarkus-core-deployment")
    implementation(project(":outbox-kafka-quarkus"))
    implementation("io.quarkus:quarkus-arc-deployment")
    implementation("io.quarkus:quarkus-hibernate-orm-deployment")
    implementation("io.quarkus:quarkus-kafka-client-deployment")
    implementation("io.quarkus:quarkus-jackson-deployment")
    implementation("io.quarkus:quarkus-datasource-deployment")

    // testing
    testImplementation("io.quarkus:quarkus-micrometer")
    testImplementation("io.quarkus:quarkus-junit-internal")
    testImplementation("io.quarkus:quarkus-hibernate-orm")
    testImplementation("io.quarkus:quarkus-jdbc-postgresql")
    testImplementation("io.quarkus:quarkus-flyway")
    testImplementation("org.flywaydb:flyway-database-postgresql")
    testImplementation("io.quarkus:quarkus-kafka-client")
    testImplementation("io.quarkus:quarkus-messaging-kafka")
    testImplementation("io.smallrye.reactive:smallrye-reactive-messaging-testing")
    testImplementation("org.awaitility:awaitility")
}

// Maven Central requires a javadoc jar, but this module has only package-private classes
tasks.withType<Javadoc> {
    options.memberLevel = JavadocMemberLevel.PACKAGE
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}
