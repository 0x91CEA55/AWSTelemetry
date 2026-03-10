$version: "2.0"

namespace com.awstelemetry.traits

/// Marks a structure as a Step Functions Task state backed by a Lambda function.
@trait(selector: "structure")
structure sfnTask {
    /// CloudFormation logical ID of the Lambda function construct.
    @required
    lambdaLogicalId: String

    /// The field name on the *next* state shape where the output is merged.
    @required
    outputField: String
}

/// Marks a structure as a Step Functions Pass state (data injection without compute).
@trait(selector: "structure")
structure sfnPass {
    @required
    outputField: String
}

/// Marks a structure as a Step Functions async callback (Wait-for-Task-Token).
@trait(selector: "structure")
structure sfnAsyncCallback {
    @required
    callbackEndpoint: String

    @required
    outputField: String

    @required
    timeoutSeconds: Integer

    @required
    heartbeatSeconds: Integer
}

/// Marks a union as a Step Functions Choice state with exhaustive branching.
@trait(selector: "union")
structure sfnChoice {
    @required
    defaultState: String
}

/// Injects Task Token via SFN context object.
@trait(selector: "member")
structure sfnTaskToken {}

/// Marks a structure as a Claim-Check payload. The codegen plugin generates
/// an AST SHA-256 hash for pinning in S3 metadata.
@trait(selector: "structure")
structure claimCheckPayload {
    @required
    s3KeyPrefix: String
}

/// Configures retry behavior for a Step Functions state.
@trait(selector: "structure")
structure sfnRetry {
    @required
    errorEquals: ErrorNameList

    @required
    intervalSeconds: Integer

    @required
    maxAttempts: Integer

    @required
    backoffRate: Float
}

list ErrorNameList {
    member: String
}
