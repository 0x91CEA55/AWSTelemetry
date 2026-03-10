$version: "2.0"

namespace com.awstelemetry.models

use com.awstelemetry.traits#claimCheckPayload
use com.awstelemetry.traits#sfnAsyncCallback
use com.awstelemetry.traits#sfnPass
use com.awstelemetry.traits#sfnRetry
use com.awstelemetry.traits#sfnTask
use com.awstelemetry.traits#sfnTaskToken

// --- Shared Primitives ---
@internal
structure S3Ref {
    @required
    bucket: String

    @required
    key: String
}

@internal
structure SessionContext {
    @required
    correlationId: String

    @required
    startTimestamp: Timestamp
}

@internal
structure UserHistorySummary {
    @required
    totalListens: Integer

    @required
    segmentId: String
}

@claimCheckPayload(s3KeyPrefix: "features")
@internal
structure FeatureSet {
    @required
    featureVector: Document

    @required
    featureCount: Integer
}

@internal
structure FeatureSetReference {
    @required
    s3Ref: S3Ref

    @required
    schemaHash: String
}

@internal
structure FinalRecommendations {
    @required
    recommendedItems: RecommendedItemList

    @required
    modelVersion: String
}

list RecommendedItemList {
    member: String
}

// --- Orchestrator Flow (5 Steps) ---
@mixin
@internal
structure OrchestratorInput {
    @required
    userId: String
}

@sfnPass(outputField: "sessionContext")
@mixin
@internal
structure StateAfterInit with [OrchestratorInput] {
    @required
    sessionContext: SessionContext
}

@sfnTask(lambdaLogicalId: "FetchMetadataFn", outputField: "metadataRef")
@sfnRetry(
    errorEquals: ["States.TaskFailed"]
    intervalSeconds: 2
    maxAttempts: 3
    backoffRate: 2.0
)
@mixin
@internal
structure StateAfterMetadata with [StateAfterInit] {
    @required
    metadataRef: S3Ref
}

@sfnTask(lambdaLogicalId: "LoadHistoryFn", outputField: "historicalData")
@mixin
@internal
structure StateAfterHistoryLoad with [StateAfterMetadata] {
    @required
    historicalData: UserHistorySummary
}

@sfnTask(lambdaLogicalId: "AggregateFeaturesFn", outputField: "featureSetRef")
@mixin
@internal
structure StateAfterAggregation with [StateAfterHistoryLoad] {
    @required
    featureSetRef: FeatureSetReference
}

@sfnAsyncCallback(
    callbackEndpoint: "/compute"
    outputField: "recommendations"
    timeoutSeconds: 3600
    heartbeatSeconds: 120
)
@mixin
@internal
structure StateAfterCompute with [StateAfterAggregation] {
    @required
    recommendations: FinalRecommendations
}

// --- Compute Engine Flow ---
@mixin
@internal
structure ComputeRequestPayload with [StateAfterAggregation] {
    @required
    @sfnTaskToken
    taskToken: String
}

@sfnTask(lambdaLogicalId: "ValidatePayloadFn", outputField: "isValid")
@mixin
@internal
structure ComputeStateAfterValidation with [ComputeRequestPayload] {
    @required
    isValid: Boolean
}

@sfnTask(lambdaLogicalId: "RetrieveModelWeightsFn", outputField: "modelWeights")
@mixin
@internal
structure ComputeStateAfterWeightsLoad with [ComputeStateAfterValidation] {
    @required
    modelWeights: Document
}

@sfnTask(lambdaLogicalId: "ComputeEmbeddingsFn", outputField: "embeddings")
@internal
structure ComputeStateAfterEmbeddings with [ComputeStateAfterWeightsLoad] {
    @required
    embeddings: Document
}
