# Section 6.1 of DESIGN-003.md and Step 3 of instructions

class ComputeRequestPayloadProxy:
    def __init__(self, base_path="$states.input"):
        self._base_path = base_path

    @property
    def featureSetRef(self):
        return FeatureSetReferenceProxy(f"{self._base_path}.featureSetRef")

    @property
    def taskToken(self):
        return f"{self._base_path}.taskToken"

    def __str__(self):
        # Fix: Implement __str__ to return the path string for use in Jinja macros.
        return self._base_path

class FeatureSetReferenceProxy:
    def __init__(self, base_path):
        self._base_path = base_path

    @property
    def s3Ref(self):
        return S3RefProxy(f"{self._base_path}.s3Ref")

    @property
    def schemaHash(self):
        return f"{self._base_path}.schemaHash"

    def __str__(self):
        # Fix: Implement __str__ to return the path string for use in Jinja macros.
        return self._base_path

class S3RefProxy:
    def __init__(self, base_path):
        self._base_path = base_path

    @property
    def bucket(self):
        return f"{self._base_path}.bucket"

    @property
    def key(self):
        return f"{self._base_path}.key"

    def __str__(self):
        return self._base_path

# Added for SAM template support
class StateAfterComputeProxy:
    def __init__(self, base_path="$states.input"):
        self._base_path = base_path

    @property
    def recommendations(self):
        return FinalRecommendationsProxy(f"{self._base_path}.recommendations")

    def __str__(self):
        return self._base_path

class FinalRecommendationsProxy:
    def __init__(self, base_path):
        self._base_path = base_path

    @property
    def recommendedItems(self):
        return f"{self._base_path}.recommendedItems"

    @property
    def modelVersion(self):
        return f"{self._base_path}.modelVersion"

    def __str__(self):
        return self._base_path
