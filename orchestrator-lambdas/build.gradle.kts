plugins {
    kotlin("jvm") version "2.3.0"
    kotlin("plugin.serialization") version "2.3.0"
}

repositories {
    mavenCentral()
}

dependencies {
    // Kotlin Standard Library & Coroutines
    implementation(kotlin("stdlib"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-slf4j:1.10.2")
    
    // Serialization
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")

    // AWS SDK for Kotlin
    implementation("aws.sdk.kotlin:s3:1.4.0")
    
    // AWS Lambda Java Core
    implementation("com.amazonaws:aws-lambda-java-core:1.2.3")
    
    // AWS Smithy Telemetry API
    implementation("aws.smithy.kotlin:telemetry-api:1.6.0")
    
    // AWS CloudWatch EMF Logger
    implementation("software.amazon.cloudwatchlogs:aws-embedded-metrics:4.2.0")
    
    // SLF4J Logging
    implementation("org.slf4j:slf4j-api:2.0.12")
    implementation("org.slf4j:slf4j-simple:2.0.12")
    
    // Shared Types
    implementation(project(":shared-types-kt"))
}

tasks.test {
    useJUnitPlatform()
}
