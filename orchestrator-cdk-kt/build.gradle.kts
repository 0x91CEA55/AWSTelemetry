plugins {
    kotlin("jvm") version "2.3.0"
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("software.amazon.awscdk:aws-cdk-lib:2.178.0")
    implementation("software.constructs:constructs:10.3.0")
    implementation(project(":shared-types-kt"))
}

kotlin {
    jvmToolchain(21)
}
