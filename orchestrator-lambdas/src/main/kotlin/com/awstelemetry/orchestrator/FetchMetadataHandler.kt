package com.awstelemetry.orchestrator

import com.amazonaws.services.lambda.runtime.Context
import com.amazonaws.services.lambda.runtime.RequestHandler
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import com.awstelemetry.telemetry.TelemetryEngine
import com.awstelemetry.telemetry.TelemetryKey
import com.awstelemetry.shared.model.*

class FetchMetadataHandler(
    private val telemetry: TelemetryEngine = TelemetryEngine.default()
) : RequestHandler<StateAfterInit, StateAfterMetadata> {

    private val log = LoggerFactory.getLogger(FetchMetadataHandler::class.java)

    override fun handleRequest(input: StateAfterInit, context: Context): StateAfterMetadata = runBlocking {
        telemetry.telemetryScope {
            metric<StateAfterMetadata>(namespace = "OrchestratorEngine", name = "FetchMetadata") {
                emit(TelemetryKey.UserId, input.userId)
                log.info("Fetching metadata for user {}", input.userId)

                StateAfterMetadata {
                    userId = input.userId
                    sessionContext = input.sessionContext
                    metadataRef {
                        bucket = "my-metadata-bucket"
                        key = "metadata/${input.userId}.json"
                    }
                }
            }
        }
    }
}
