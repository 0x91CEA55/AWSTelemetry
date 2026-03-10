package com.awstelemetry.orchestrator

import com.amazonaws.services.lambda.runtime.Context
import com.amazonaws.services.lambda.runtime.RequestHandler
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import com.awstelemetry.telemetry.TelemetryEngine
import com.awstelemetry.telemetry.TelemetryKey
import com.awstelemetry.shared.model.*

class LoadHistoryHandler(
    private val telemetry: TelemetryEngine = TelemetryEngine.default()
) : RequestHandler<StateAfterMetadata, StateAfterHistoryLoad> {

    private val log = LoggerFactory.getLogger(LoadHistoryHandler::class.java)

    override fun handleRequest(input: StateAfterMetadata, context: Context): StateAfterHistoryLoad = runBlocking {
        telemetry.telemetryScope {
            metric<StateAfterHistoryLoad>(namespace = "OrchestratorEngine", name = "LoadHistory") {
                emit(TelemetryKey.UserId, input.userId)
                log.info("Loading history for user {}", input.userId)

                StateAfterHistoryLoad {
                    userId = input.userId
                    sessionContext = input.sessionContext
                    metadataRef = input.metadataRef
                    historicalData {
                        totalListens = 42
                        segmentId = "power-user"
                    }
                }
            }
        }
    }
}
