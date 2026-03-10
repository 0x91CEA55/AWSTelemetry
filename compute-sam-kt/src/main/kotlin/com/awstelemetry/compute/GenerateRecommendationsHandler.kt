package com.awstelemetry.compute

import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.GetObjectRequest
import aws.smithy.kotlin.runtime.content.decodeToString
import com.amazonaws.services.lambda.runtime.Context
import com.amazonaws.services.lambda.runtime.RequestHandler
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import org.slf4j.LoggerFactory
import com.awstelemetry.telemetry.TelemetryEngine
import com.awstelemetry.telemetry.TelemetryKey
import com.awstelemetry.shared.model.*

class GenerateRecommendationsHandler(
    private val s3Client: S3Client = S3Client { region = "us-east-1" },
    private val telemetry: TelemetryEngine = TelemetryEngine.default()
) : RequestHandler<InvokeComputeRequest, StateAfterCompute> {

    private val log = LoggerFactory.getLogger(GenerateRecommendationsHandler::class.java)

    override fun handleRequest(input: InvokeComputeRequest, context: Context): StateAfterCompute = runBlocking {
        telemetry.telemetryScope {
            metric<StateAfterCompute>(namespace = "ComputeEngine", name = "GenerationStep") {
                
                log.info("Downloading claim-check feature set from S3.")

                // 1. Retrieve and process the Claim-Check Payload (FeatureSet) within the block
                val featureCount = s3Client.getObject(GetObjectRequest {
                    bucket = input.featureSetRef!!.s3Ref!!.bucket
                    key = input.featureSetRef!!.s3Ref!!.key
                }) { response ->
                    val storedHash = response.metadata?.get("x-schema-hash")
                    
                    // 2. Deterministic Architecture Validation (Prevents silent drift)
                    require(storedHash == FeatureSetSchema.FINGERPRINT) {
                        "Schema drift detected! Expected AST Hash ${FeatureSetSchema.FINGERPRINT}, got $storedHash. " +
                        "The payload in S3 was written by an incompatible version of the Orchestrator."
                    }

                    // 3. Safe deserialization (Simplified for prototype)
                    val payloadString = response.body?.decodeToString() ?: throw IllegalStateException("Empty S3 Body")
                    val json = Json.parseToJsonElement(payloadString).jsonObject
                    json["featureCount"]?.jsonPrimitive?.int ?: 0
                }

                log.info("Successfully parsed features. Feature count: {}", featureCount)

                // 4. Algorithm (Mocked for this implementation)
                val recs = listOf("item_A", "item_B", "item_C")

                // Return refined result using standardized property names
                StateAfterCompute {
                    userId = input.userId
                    sessionContext = input.sessionContext
                    metadataRef = input.metadataRef
                    historicalData = input.historicalData
                    featureSetRef = input.featureSetRef
                    recommendations {
                        recommendedItems = recs
                        modelVersion = "v1.0.0"
                    }
                }
            }
        }
    }
}
