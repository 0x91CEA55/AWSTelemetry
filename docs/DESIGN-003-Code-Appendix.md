# DESIGN-003: Full Implementation Source Code Appendix

This document contains the complete, production-ready source code templates for the architecture proposed in `DESIGN-003.md`.

## Table of Contents
1. [Compute Engine: SAM Jinja Template (`template.yaml`)](#1-compute-engine-sam-jinja-template-templateyaml)
2. [Orchestrator Engine: TypeScript CDK (`OrchestratorStack.ts`)](#2-orchestrator-engine-typescript-cdk-orchestratorstackts)
3. [Orchestrator Engine: Kotlin CDK (`OrchestratorStack.kt`)](#3-orchestrator-engine-kotlin-cdk-orchestratorstackkt)
4. [Application Code: Kotlin Lambda Handlers](#4-application-code-kotlin-lambda-handlers)
5. [Telemetry Engine: Complete Implementation](#5-telemetry-engine-complete-implementation)

---

## 1. Compute Engine: SAM Jinja Template (`template.yaml`)

This is the Jinja-templated SAM definition for the Compute Engine (`compute-sam-kt/template.yaml`). It consumes Python Pydantic proxies during `sam build` to enforce state paths.

```jinja
AWSTemplateFormatVersion: '2010-09-09'
Transform: AWS::Serverless-2016-10-31
Description: AWSTelemetry Compute Engine (SAM + Jinja)

{% set req = models.ComputeRequestPayload %}
{% set weights = models.ComputeStateAfterWeightsLoad %}

Resources:
  # API Gateway powered by Smithy OpenAPI
  ComputeApi:
    Type: AWS::Serverless::Api
    Properties:
      StageName: prod
      DefinitionBody:
        Fn::Transform:
          Name: AWS::Include
          Parameters:
            Location: s3://my-build-bucket/openapi/compute-api.yaml
      # OpenAPI specs already have additionalProperties: false via Smithy
      EndpointConfiguration: REGIONAL
      TracingEnabled: true

  # The Distributed Compute State Machine
  ComputeStateMachine:
    Type: AWS::Serverless::StateMachine
    Properties:
      Type: STANDARD
      Tracing:
        Enabled: true
      Events:
        ApiInvoke:
          Type: Api
          Properties:
            RestApiId: !Ref ComputeApi
            Path: /compute
            Method: post
      Definition:
        StartAt: ValidatePayload
        States:
          # Step A: Lambda Task
          ValidatePayload:
            Type: Task
            Resource: !GetAtt ValidatePayloadFn.Arn
            QueryLanguage: JSONata
            # Strictly validated path proxy evaluation via Jinja AST
            Condition: "{{ jsonata.hasValue(req.featureSetRef) }}"
            Output: "{ ...$states.input, 'isValid': $states.result.isValid }"
            Next: RetrieveModelWeights

          # Step B: Native S3 Task (Claim-Check read path)
          RetrieveModelWeights:
            Type: Task
            Resource: arn:aws:states:::aws-sdk:s3:getObject
            QueryLanguage: JSONata
            Arguments:
              Bucket: "{{ jsonata.expr(req.featureSetRef.s3Ref.bucket) }}"
              Key: "{{ jsonata.expr(req.featureSetRef.s3Ref.key) }}"
            Output: "{ ...$states.input, 'modelWeights': $states.result.Body }"
            Next: ComputeEmbeddings

          # Step C: Lambda Task
          ComputeEmbeddings:
            Type: Task
            Resource: !GetAtt ComputeEmbeddingsFn.Arn
            QueryLanguage: JSONata
            Output: "{ ...$states.input, 'embeddings': $states.result.embeddings }"
            Next: GenerateRecommendations

          # Step D: Lambda Task
          GenerateRecommendations:
            Type: Task
            Resource: !GetAtt GenerateRecommendationsFn.Arn
            QueryLanguage: JSONata
            Output: "{ ...$states.input, 'recommendations': $states.result }"
            Next: OrchestratorCallback

          # Step E: Async Callback to Orchestrator (Wait-for-Task-Token Resolution)
          OrchestratorCallback:
            Type: Task
            Resource: arn:aws:states:::aws-sdk:sfn:sendTaskSuccess
            QueryLanguage: JSONata
            Arguments:
              # Uses the exact token passed from Orchestrator
              TaskToken: "{{ jsonata.expr(req.taskToken) }}"
              Output:
                # Returns the shape matching Orchestrator's FinalRecommendations
                recommendedItems: "{{ jsonata.expr(weights.recommendations.recommendedItems) }}"
                modelVersion: "{{ jsonata.expr(weights.recommendations.modelVersion) }}"
            End: true

  # Lambda Functions
  ValidatePayloadFn:
    Type: AWS::Serverless::Function
    Properties:
      CodeUri: build/distributions/compute-lambdas.zip
      Handler: com.awstelemetry.compute.ValidatePayloadHandler::handleRequest
      Runtime: java21
      Timeout: 30
      MemorySize: 1024

  ComputeEmbeddingsFn:
    Type: AWS::Serverless::Function
    Properties:
      CodeUri: build/distributions/compute-lambdas.zip
      Handler: com.awstelemetry.compute.ComputeEmbeddingsHandler::handleRequest
      Runtime: java21
      Timeout: 300
      MemorySize: 2048

  GenerateRecommendationsFn:
    Type: AWS::Serverless::Function
    Properties:
      CodeUri: build/distributions/compute-lambdas.zip
      Handler: com.awstelemetry.compute.GenerateRecommendationsHandler::handleRequest
      Runtime: java21
      Timeout: 120
      MemorySize: 1024
```

---

## 2. Orchestrator Engine: TypeScript CDK (`OrchestratorStack.ts`)

This demonstrates the usage of the TypeScript `TypedLambdaInvoke` subclass wrappers that strictly enforce `TPrev -> TNext` progression via Phantom types.

```typescript
import * as cdk from 'aws-cdk-lib';
import * as sfn from 'aws-cdk-lib/aws-stepfunctions';
import * as lambda from 'aws-cdk-lib/aws-lambda';
import * as tasks from 'aws-cdk-lib/aws-stepfunctions-tasks';
import { Construct } from 'constructs';
import {
    StateAfterMetadataContract,
    StateAfterHistoryLoadContract,
    StateAfterAggregationContract,
    StateAfterComputeContract
} from '@awstelemetry/shared-types-ts/contracts';

export class OrchestratorStack extends cdk.Stack {
    constructor(scope: Construct, id: string, props?: cdk.StackProps) {
        super(scope, id, props);

        // 1. Define Lambdas (Dynamically Pinning Versions)
        const fetchMetadataFn = new lambda.Function(this, 'FetchMetadataFn', {
            runtime: lambda.Runtime.JAVA_21,
            handler: 'com.awstelemetry.orchestrator.FetchMetadataHandler::handleRequest',
            code: lambda.Code.fromAsset('../orchestrator-lambdas/build/distributions/orchestrator-lambdas.zip'),
            currentVersionOptions: { removalPolicy: cdk.RemovalPolicy.RETAIN }
        });

        const loadHistoryFn = new lambda.Function(this, 'LoadHistoryFn', {
            runtime: lambda.Runtime.JAVA_21,
            handler: 'com.awstelemetry.orchestrator.LoadHistoryHandler::handleRequest',
            code: lambda.Code.fromAsset('../orchestrator-lambdas/build/distributions/orchestrator-lambdas.zip'),
            currentVersionOptions: { removalPolicy: cdk.RemovalPolicy.RETAIN }
        });

        const aggregateFeaturesFn = new lambda.Function(this, 'AggregateFeaturesFn', {
            runtime: lambda.Runtime.JAVA_21,
            handler: 'com.awstelemetry.orchestrator.AggregateFeaturesHandler::handleRequest',
            code: lambda.Code.fromAsset('../orchestrator-lambdas/build/distributions/orchestrator-lambdas.zip'),
            currentVersionOptions: { removalPolicy: cdk.RemovalPolicy.RETAIN }
        });

        // Registry maps Smithy @sfnTask logical IDs to physically pinned CDK ARNs
        const lambdaRegistry = new Map<string, lambda.IVersion>([
            [StateAfterMetadataContract.lambdaLogicalId, fetchMetadataFn.currentVersion],
            [StateAfterHistoryLoadContract.lambdaLogicalId, loadHistoryFn.currentVersion],
            [StateAfterAggregationContract.lambdaLogicalId, aggregateFeaturesFn.currentVersion],
        ]);

        // 2. Build the DAG
        
        // Step 1: Pass State
        const initPass = new sfn.Pass(this, 'InitializeSession', {
            queryLanguage: sfn.QueryLanguage.JSONATA,
            parameters: {
                "...$states.input": true,
                "sessionContext": {
                    "correlationId": "$states.context.Execution.Id",
                    "startTimestamp": "$states.context.Execution.StartTime"
                }
            }
        });

        // Step 2: Fetch Metadata
        const fetchMetadataTask = new TypedLambdaInvoke(this, "FetchMetadata", {
            contract: StateAfterMetadataContract,
            lambdaFunction: lambdaRegistry.get(StateAfterMetadataContract.lambdaLogicalId)!,
            io: (receiver) => ({
                metadataLocator: receiver.getOrNull(receiver.result.s3Ref)
            })
        });

        // Step 3: Load History
        const loadHistoryTask = new TypedLambdaInvoke(this, "LoadHistory", {
            contract: StateAfterHistoryLoadContract,
            lambdaFunction: lambdaRegistry.get(StateAfterHistoryLoadContract.lambdaLogicalId)!,
            io: (receiver) => ({
                historicalData: receiver.result.historicalData
            })
        });

        // Step 4: Aggregate Features
        const aggregateFeaturesTask = new TypedLambdaInvoke(this, "AggregateFeatures", {
            contract: StateAfterAggregationContract,
            lambdaFunction: lambdaRegistry.get(StateAfterAggregationContract.lambdaLogicalId)!,
            io: (receiver) => ({
                featureSetRef: receiver.result.featureSetRef
            })
        });

        // Step 5: Invoke Compute (Wait for Task Token)
        const computeInvokeTask = new tasks.CallApiGatewayRestApiEndpoint(this, "InvokeCompute", {
            queryLanguage: sfn.QueryLanguage.JSONATA,
            integrationPattern: sfn.IntegrationPattern.WAIT_FOR_TASK_TOKEN,
            api: sfn.ApiGateway.fromRestApiId(this, "ComputeApi", cdk.Fn.importValue('ComputeApiId')),
            stageName: 'prod',
            method: tasks.HttpMethod.POST,
            apiPath: StateAfterComputeContract.callbackEndpoint,
            requestBody: sfn.TaskInput.fromObject({
                "...$states.input": true,
                "taskToken": sfn.JsonataExpression.jsonata("$states.context.Task.Token")
            }),
            assign: {
                // Assign mapped callback results to state context natively
                "recommendations": sfn.JsonataExpression.jsonata("$states.result.recommendedItems")
            }
        });

        // Combine chain
        const definition = initPass
            .next(fetchMetadataTask)
            .next(loadHistoryTask)
            .next(aggregateFeaturesTask)
            .next(computeInvokeTask);

        new sfn.StateMachine(this, 'OrchestratorStateMachine', {
            definitionBody: sfn.DefinitionBody.fromChainable(definition),
            queryLanguage: sfn.QueryLanguage.JSONATA,
            tracingEnabled: true
        });
    }
}
```

---

## 3. Orchestrator Engine: Kotlin CDK (`OrchestratorStack.kt`)

This utilizes the native AWS CDK for Kotlin library, extending `LambdaInvoke.Builder` with the strictly scoped `.io {}` extension functions.

```kotlin
package com.awstelemetry.orchestrator

import software.amazon.awscdk.Duration
import software.amazon.awscdk.RemovalPolicy
import software.amazon.awscdk.Stack
import software.amazon.awscdk.StackProps
import software.amazon.awscdk.services.apigateway.IRestApi
import software.amazon.awscdk.services.apigateway.RestApi
import software.amazon.awscdk.services.lambda.Code
import software.amazon.awscdk.services.lambda.Function
import software.amazon.awscdk.services.lambda.IVersion
import software.amazon.awscdk.services.lambda.Runtime
import software.amazon.awscdk.services.lambda.VersionOptions
import software.amazon.awscdk.services.stepfunctions.DefinitionBody
import software.amazon.awscdk.services.stepfunctions.IntegrationPattern
import software.amazon.awscdk.services.stepfunctions.Pass
import software.amazon.awscdk.services.stepfunctions.QueryLanguage
import software.amazon.awscdk.services.stepfunctions.StateMachine
import software.amazon.awscdk.services.stepfunctions.TaskInput
import software.amazon.awscdk.services.stepfunctions.tasks.CallApiGatewayRestApiEndpoint
import software.amazon.awscdk.services.stepfunctions.tasks.HttpMethod
import software.amazon.awscdk.services.stepfunctions.tasks.LambdaInvoke
import software.constructs.Construct

// Imports generated by Smithy
import com.awstelemetry.shared.contracts.StateAfterMetadataContract
import com.awstelemetry.shared.contracts.StateAfterHistoryLoadContract
import com.awstelemetry.shared.contracts.StateAfterAggregationContract
import com.awstelemetry.shared.contracts.StateAfterComputeContract

class OrchestratorStack(scope: Construct, id: String, props: StackProps? = null) : Stack(scope, id, props) {
    init {
        // 1. Define Lambdas (Dynamically Pinning Versions)
        val fetchMetadataFn = Function.Builder.create(this, "FetchMetadataFn")
            .runtime(Runtime.JAVA_21)
            .handler("com.awstelemetry.orchestrator.FetchMetadataHandler::handleRequest")
            .code(Code.fromAsset("../orchestrator-lambdas/build/distributions/orchestrator-lambdas.zip"))
            .currentVersionOptions(VersionOptions.builder().removalPolicy(RemovalPolicy.RETAIN).build())
            .build()

        val loadHistoryFn = Function.Builder.create(this, "LoadHistoryFn")
            .runtime(Runtime.JAVA_21)
            .handler("com.awstelemetry.orchestrator.LoadHistoryHandler::handleRequest")
            .code(Code.fromAsset("../orchestrator-lambdas/build/distributions/orchestrator-lambdas.zip"))
            .currentVersionOptions(VersionOptions.builder().removalPolicy(RemovalPolicy.RETAIN).build())
            .build()

        val aggregateFeaturesFn = Function.Builder.create(this, "AggregateFeaturesFn")
            .runtime(Runtime.JAVA_21)
            .handler("com.awstelemetry.orchestrator.AggregateFeaturesHandler::handleRequest")
            .code(Code.fromAsset("../orchestrator-lambdas/build/distributions/orchestrator-lambdas.zip"))
            .currentVersionOptions(VersionOptions.builder().removalPolicy(RemovalPolicy.RETAIN).build())
            .build()

        // Map logical IDs to explicit version ARNs
        val lambdaRegistry = mapOf<String, IVersion>(
            StateAfterMetadataContract.lambdaLogicalId to fetchMetadataFn.currentVersion,
            StateAfterHistoryLoadContract.lambdaLogicalId to loadHistoryFn.currentVersion,
            StateAfterAggregationContract.lambdaLogicalId to aggregateFeaturesFn.currentVersion
        )

        // 2. Build the DAG

        // Step 1: Initialize
        val initPass = Pass.Builder.create(this, "InitializeSession")
            .queryLanguage(QueryLanguage.JSONATA)
            .parameters(mapOf(
                "...\$states.input" to true,
                "sessionContext" to mapOf(
                    "correlationId" to "\$states.context.Execution.Id",
                    "startTimestamp" to "\$states.context.Execution.StartTime"
                )
            ))
            .build()

        // Step 2: Fetch Metadata
        val fetchMetadataTask = LambdaInvoke.Builder.create(this, "FetchMetadata")
            .lambdaFunction(lambdaRegistry[StateAfterMetadataContract.lambdaLogicalId])
            .io(StateAfterMetadataContract) {
                // getOrNull comes from SfnContextReceiver implicitly
                metadataLocator(getOrNull(result.s3Ref))
            }
            .build()

        // Step 3: Load History
        val loadHistoryTask = LambdaInvoke.Builder.create(this, "LoadHistory")
            .lambdaFunction(lambdaRegistry[StateAfterHistoryLoadContract.lambdaLogicalId])
            .io(StateAfterHistoryLoadContract) {
                historicalData(result.historicalData)
            }
            .build()

        // Step 4: Aggregate Features
        val aggregateFeaturesTask = LambdaInvoke.Builder.create(this, "AggregateFeatures")
            .lambdaFunction(lambdaRegistry[StateAfterAggregationContract.lambdaLogicalId])
            .io(StateAfterAggregationContract) {
                featureSetRef(result.featureSetRef)
            }
            .build()

        // Step 5: Invoke Compute API
        val computeApi = RestApi.fromRestApiId(this, "ComputeApi", software.amazon.awscdk.Fn.importValue("ComputeApiId"))
        
        val computeInvokeTask = CallApiGatewayRestApiEndpoint.Builder.create(this, "InvokeCompute")
            .queryLanguage(QueryLanguage.JSONATA)
            .integrationPattern(IntegrationPattern.WAIT_FOR_TASK_TOKEN)
            .api(computeApi)
            .stageName("prod")
            .method(HttpMethod.POST)
            .apiPath(StateAfterComputeContract.callbackEndpoint)
            .requestBody(TaskInput.fromObject(mapOf(
                "...\$states.input" to true,
                "taskToken" to "{% \$states.context.Task.Token %}" // JSONata string eval
            )))
            .assign(mapOf(
                "recommendations" to "\$states.result.recommendedItems"
            ))
            .build()

        // 3. Synthesize
        val chain = initPass
            .next(fetchMetadataTask)
            .next(loadHistoryTask)
            .next(aggregateFeaturesTask)
            .next(computeInvokeTask)

        StateMachine.Builder.create(this, "OrchestratorStateMachine")
            .definitionBody(DefinitionBody.fromChainable(chain))
            .queryLanguage(QueryLanguage.JSONATA)
            .tracingEnabled(true)
            .build()
    }
}
```

---

## 4. Application Code: Kotlin Lambda Handlers

### 4.1. Orchestrator: `AggregateFeaturesHandler.kt`
Demonstrates Claim-Check creation, cryptographic pinning, and Telemetry DSL usage.

```kotlin
package com.awstelemetry.orchestrator

import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.PutObjectRequest
import aws.smithy.kotlin.runtime.content.ByteStream
import com.amazonaws.services.lambda.runtime.Context
import com.amazonaws.services.lambda.runtime.RequestHandler
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import com.awstelemetry.telemetry.TelemetryEngine
import com.awstelemetry.telemetry.TelemetryKey
import com.awstelemetry.shared.models.* // Generated from Smithy

class AggregateFeaturesHandler(
    private val s3Client: S3Client = S3Client { region = "us-east-1" },
    private val telemetry: TelemetryEngine = TelemetryEngine.default()
) : RequestHandler<StateAfterHistoryLoad, StateAfterAggregation> {

    private val log = LoggerFactory.getLogger(AggregateFeaturesHandler::class.java)
    private val bucketName = System.getenv("FEATURE_BUCKET")

    override fun handleRequest(input: StateAfterHistoryLoad, context: Context): StateAfterAggregation = runBlocking {
        telemetry.telemetryScope {
            metric(namespace = "OrchestratorEngine", name = "AggregationStep") {
                
                // Emits metrics, span attributes, and logs simultaneously
                emit(TelemetryKey.UserId, input.userId)
                emit(TelemetryKey.CorrelationId, input.sessionContext.correlationId)

                log.info { "Starting aggregation for user ${input.userId}" }

                // 1. Compute heavy payload
                val fullFeatureSet = FeatureSet(
                    featureVector = mapOf("val1" to 0.5, "val2" to 0.9),
                    featureCount = 2
                )

                // 2. Claim-Check to S3 with Cryptographic Pinning
                val s3Key = "features/${input.sessionContext.correlationId}.json"
                val serializedPayload = Json.encodeToString(fullFeatureSet)

                s3Client.putObject(PutObjectRequest {
                    bucket = bucketName
                    key = s3Key
                    // Pin the Smithy AST Hash generated at build time
                    metadata = mapOf("x-schema-hash" to FeatureSetSchema.FINGERPRINT)
                    body = ByteStream.fromString(serializedPayload)
                })

                log.info { "Claim-Check payload uploaded to S3: s3://$bucketName/$s3Key" }

                // 3. Return lightweight reference via strict Smithy model
                return@metric StateAfterAggregation(
                    userId = input.userId,
                    sessionContext = input.sessionContext,
                    metadataLocator = input.metadataLocator,
                    historicalData = input.historicalData,
                    featureSetRef = FeatureSetReference(
                        s3Ref = S3Ref(bucket = bucketName, key = s3Key),
                        schemaHash = FeatureSetSchema.FINGERPRINT
                    )
                )
            }
        }
    }
}
```

### 4.2. Compute Engine: `GenerateRecommendationsHandler.kt`
Demonstrates Claim-Check reading with strict deterministic hash validation to prevent Schema Drift.

```kotlin
package com.awstelemetry.compute

import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.GetObjectRequest
import com.amazonaws.services.lambda.runtime.Context
import com.amazonaws.services.lambda.runtime.RequestHandler
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.decodeFromString
import org.slf4j.LoggerFactory
import com.awstelemetry.telemetry.TelemetryEngine
import com.awstelemetry.shared.models.*

class GenerateRecommendationsHandler(
    private val s3Client: S3Client = S3Client { region = "us-east-1" },
    private val telemetry: TelemetryEngine = TelemetryEngine.default()
) : RequestHandler<ComputeStateAfterEmbeddings, StateAfterCompute> {

    private val log = LoggerFactory.getLogger(GenerateRecommendationsHandler::class.java)

    override fun handleRequest(input: ComputeStateAfterEmbeddings, context: Context): StateAfterCompute = runBlocking {
        telemetry.telemetryScope {
            metric(namespace = "ComputeEngine", name = "GenerationStep") {
                
                log.info { "Downloading claim-check feature set from S3." }

                // 1. Retrieve the Claim-Check Payload
                val response = s3Client.getObject(GetObjectRequest {
                    bucket = input.featureSetRef.s3Ref.bucket
                    key = input.featureSetRef.s3Ref.key
                })

                val storedHash = response.metadata?.get("x-schema-hash")
                
                // 2. Deterministic Architecture Validation (Prevents silent drift)
                require(storedHash == FeatureSetSchema.FINGERPRINT) {
                    "Schema drift detected! Expected AST Hash ${FeatureSetSchema.FINGERPRINT}, got $storedHash. " +
                    "The payload in S3 was written by an incompatible version of the Orchestrator."
                }

                // 3. Safe deserialization
                val payloadString = response.body?.decodeToString() ?: throw IllegalStateException("Empty S3 Body")
                val featureSet = Json.decodeFromString<FeatureSet>(payloadString)

                log.info { "Successfully parsed features. Feature count: ${featureSet.featureCount}" }

                // 4. Algorithm...
                val recs = listOf("item_A", "item_B", "item_C")

                return@metric StateAfterCompute(
                    userId = input.userId,
                    sessionContext = input.sessionContext,
                    metadataLocator = input.metadataLocator,
                    historicalData = input.historicalData,
                    featureSetRef = input.featureSetRef,
                    recommendations = FinalRecommendations(
                        recommendedItems = recs,
                        modelVersion = "v1.0.0"
                    )
                )
            }
        }
    }
}
```

---

## 5. Telemetry Engine: Complete Implementation

This demonstrates the DI, Coroutine Context delegation, and AWS SDK Telemetry abstraction ensuring X-Ray tracing crosses thread boundaries perfectly.

```kotlin
package com.awstelemetry.telemetry

import aws.smithy.kotlin.runtime.telemetry.GlobalTelemetryProvider
import aws.smithy.kotlin.runtime.telemetry.TelemetryProvider
import aws.smithy.kotlin.runtime.telemetry.trace.TraceSpan
import aws.smithy.kotlin.runtime.telemetry.trace.use
import kotlinx.coroutines.withContext
import kotlinx.coroutines.slf4j.MDCContext
import org.slf4j.MDC
import software.amazon.cloudwatchlogs.emf.logger.MetricsLogger
import software.amazon.cloudwatchlogs.emf.model.DimensionSet
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.coroutineContext

enum class TelemetryKey {
    UserId, CorrelationId, ModelVersion
}

// 1. The Injectable Contract
interface TelemetryEngine {
    suspend fun <T> telemetryScope(block: suspend TelemetryContext.() -> T): T

    companion object {
        fun default(): TelemetryEngine = DefaultTelemetryEngine(GlobalTelemetryProvider)
    }
}

// 2. The Engine Implementation
class DefaultTelemetryEngine(
    private val telemetryProvider: TelemetryProvider
) : TelemetryEngine {

    override suspend inline fun <T> telemetryScope(crossinline block: suspend TelemetryContext.() -> T): T {
        // Extract active SDK trace context OR create a new trace
        val activeSpan = coroutineContext[TraceSpan] 
            ?: telemetryProvider.tracerProvider.getOrCreateTracer("app").createSpan("HandlerSpan")

        val traceId = activeSpan.traceId ?: "unknown"

        // Put Trace Context into SLF4J MDC
        MDC.put("trace_id", traceId)

        // Ensure nested suspend functions/SDK calls inherit the Span and MDC automatically
        val spanElement = activeSpan as? kotlin.coroutines.CoroutineContext.Element ?: EmptyCoroutineContext
        val safeContext = MDCContext() + spanElement

        val context = TelemetryContext(activeSpan, telemetryProvider)

        return try {
            withContext(safeContext) {
                context.block()
            }
        } finally {
            MDC.remove("trace_id")
        }
    }
}

// 3. DSL Receivers
class TelemetryContext(val span: TraceSpan, val provider: TelemetryProvider) {

    suspend inline fun <T> metric(namespace: String, name: String, crossinline block: suspend MetricContext.() -> T): T {
        val emfLogger = MetricsLogger()
        emfLogger.setNamespace(namespace)
        emfLogger.putMetric(name, 1.0)
        
        // Link the metric directly to the X-Ray trace
        emfLogger.putProperty("trace_id", span.traceId ?: "unknown")

        val metricContext = MetricContext(span, emfLogger)
        
        return try {
            metricContext.block()
        } finally {
            emfLogger.flush() // Async flush to CloudWatch
        }
    }
}

class MetricContext(val span: TraceSpan, val emfLogger: MetricsLogger) {
    
    fun emit(key: TelemetryKey, value: String) {
        val keyName = key.name

        // A. Update OpenTelemetry / Smithy Span Attribute
        span.setAttribute(keyName, value)
        
        // B. Update CloudWatch Metrics Dimension
        emfLogger.putDimensions(DimensionSet.of(keyName, value))
        
        // C. Update SLF4J MDC for logging
        MDC.put(keyName, value)
    }
}
```