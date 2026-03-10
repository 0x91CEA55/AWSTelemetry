package com.awstelemetry.orchestrator

import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.PutObjectRequest
import aws.smithy.kotlin.runtime.content.ByteStream
import aws.smithy.kotlin.runtime.content.buildDocument
import com.amazonaws.services.lambda.runtime.Context
import com.amazonaws.services.lambda.runtime.RequestHandler
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import com.awstelemetry.telemetry.TelemetryEngine
import com.awstelemetry.telemetry.TelemetryKey
import com.awstelemetry.shared.model.* // Generated from Smithy

class AggregateFeaturesHandler(
    private val s3Client: S3Client = S3Client { region = "us-east-1" },
    private val telemetry: TelemetryEngine = TelemetryEngine.default()
) : RequestHandler<StateAfterHistoryLoad, StateAfterAggregation> {

    private val log = LoggerFactory.getLogger(AggregateFeaturesHandler::class.java)
    private val bucketName = System.getenv("FEATURE_BUCKET") ?: "my-feature-bucket"

    override fun handleRequest(input: StateAfterHistoryLoad, context: Context): StateAfterAggregation = runBlocking {
        telemetry.telemetryScope {
            metric<StateAfterAggregation>(namespace = "OrchestratorEngine", name = "AggregationStep") {
                
                // Emits metrics, span attributes, and logs simultaneously
                emit(TelemetryKey.UserId, input.userId)
                emit(TelemetryKey.CorrelationId, input.sessionContext!!.correlationId)

                log.info("Starting aggregation for user {}", input.userId)

                // 1. Compute heavy payload (Simulated for prototype)
                val fullFeatureSet = FeatureSet {
                    featureVector = buildDocument {
                        "val1" to 0.5
                        "val2" to 0.9
                    }
                    featureCount = 2
                }

                // 2. Claim-Check to S3 with Cryptographic Pinning
                val s3Key = "features/${input.sessionContext!!.correlationId}.json"
                
                // Note: Standard Smithy generated models don't have Json serialization by default unless project is full.
                // For this prototype we manually serialize or use the generated serde if available.
                // Since we didn't generate a full project, we'll use a manual JSON string for the payload.
                val serializedPayload = """{"featureCount": 2, "featureVector": {"val1": 0.5, "val2": 0.9}}"""

                s3Client.putObject(PutObjectRequest {
                    bucket = bucketName
                    key = s3Key
                    metadata = mapOf("x-schema-hash" to FeatureSetSchema.FINGERPRINT)
                    body = ByteStream.fromString(serializedPayload)
                })

                log.info("Claim-Check payload uploaded to S3: s3://{}/{}", bucketName, s3Key)

                // 3. Return lightweight reference via strict Smithy model
                StateAfterAggregation {
                    userId = input.userId
                    sessionContext = input.sessionContext
                    metadataRef = input.metadataRef
                    historicalData = input.historicalData
                    featureSetRef {
                        s3Ref {
                            bucket = bucketName
                            key = s3Key
                        }
                        schemaHash = FeatureSetSchema.FINGERPRINT
                    }
                }
            }
        }
    }
}
