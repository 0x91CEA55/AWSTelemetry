plugins {
    java
    id("software.amazon.smithy.gradle.smithy-jar") version "1.4.0"
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("software.amazon.smithy:smithy-aws-apigateway-traits:1.50.0")
    implementation("software.amazon.smithy:smithy-aws-traits:1.50.0")
    implementation("software.amazon.smithy:smithy-openapi:1.50.0")
    implementation("software.amazon.smithy:smithy-model:1.50.0")
    
    smithyBuild("software.amazon.smithy.kotlin:smithy-aws-kotlin-codegen:0.35.28")
    smithyBuild("software.amazon.smithy.typescript:smithy-typescript-codegen:0.21.0")
}
