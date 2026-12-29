plugins {
    kotlin("jvm") version "2.0.21"
    application
}

group = "inkgarnet"
version = "1.0.0"

repositories { mavenCentral() }

val ktorVersion = "3.0.1"
dependencies {
    implementation("io.ktor:ktor-server-core:$ktorVersion")
    implementation("io.ktor:ktor-server-netty:$ktorVersion")
    implementation("io.ktor:ktor-server-status-pages:$ktorVersion")
    implementation("com.fasterxml.jackson.core:jackson-databind:2.18.0")
    implementation("org.postgresql:postgresql:42.7.4")
    implementation("org.mariadb.jdbc:mariadb-java-client:3.5.0")
    implementation("com.zaxxer:HikariCP:6.0.0")
    implementation("com.ibm.icu:icu4j:76.1")
    implementation("io.nats:jnats:2.20.4")
    implementation("ch.qos.logback:logback-classic:1.5.12")
}

kotlin { jvmToolchain(21) }

application { mainClass.set("inkgarnet.MainKt") }

tasks.jar {
    archiveFileName.set("app.jar")
    manifest { attributes["Main-Class"] = "inkgarnet.MainKt" }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

tasks.register<Copy>("copyRuntime") {
    from(configurations.runtimeClasspath)
    into(layout.buildDirectory.dir("runtime"))
}