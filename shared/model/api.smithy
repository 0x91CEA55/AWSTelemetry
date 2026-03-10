$version: "2.0"

namespace com.awstelemetry.api

use com.awstelemetry.models#ComputeRequestPayload
use com.awstelemetry.models#FeatureSet
use com.awstelemetry.models#StateAfterAggregation
use com.awstelemetry.models#StateAfterCompute
use com.awstelemetry.models#StateAfterHistoryLoad
use com.awstelemetry.models#StateAfterInit
use com.awstelemetry.models#StateAfterMetadata

@aws.protocols#restJson1
@aws.apigateway#requestValidator("full")
service ComputeService {
    version: "2026-03-07"
    operations: [
        InvokeCompute
        RegisterFeatureSet
        GetStateAfterInit
        GetStateAfterMetadata
        GetStateAfterHistoryLoad
        GetStateAfterAggregation
    ]
}

@http(method: "POST", uri: "/features")
operation RegisterFeatureSet {
    input: FeatureSet
}

@http(method: "POST", uri: "/compute")
operation InvokeCompute {
    input: ComputeRequest
    output: StateAfterComputeOutput
}

structure ComputeRequest with [ComputeRequestPayload] {}

structure StateAfterInitOutput with [StateAfterInit] {}

structure StateAfterMetadataOutput with [StateAfterMetadata] {}

structure StateAfterHistoryLoadOutput with [StateAfterHistoryLoad] {}

structure StateAfterAggregationOutput with [StateAfterAggregation] {}

structure StateAfterComputeOutput with [StateAfterCompute] {}

@readonly
@http(method: "GET", uri: "/state/init")
operation GetStateAfterInit {
    output: StateAfterInitOutput
}

@readonly
@http(method: "GET", uri: "/state/metadata")
operation GetStateAfterMetadata {
    output: StateAfterMetadataOutput
}

@readonly
@http(method: "GET", uri: "/state/history")
operation GetStateAfterHistoryLoad {
    output: StateAfterHistoryLoadOutput
}

@readonly
@http(method: "GET", uri: "/state/aggregation")
operation GetStateAfterAggregation {
    output: StateAfterAggregationOutput
}
