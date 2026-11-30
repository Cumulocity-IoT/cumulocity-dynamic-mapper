# MappingValidationResult
## Properties

| Name | Type | Description | Notes |
|------------ | ------------- | ------------- | -------------|
| **valid** | **Boolean** | True when saving the mapping would not be rejected by validation | [optional] [default to null] |
| **errors** | **List** | The individual validation error codes; empty when valid | [optional] [default to null] |
| **details** | [**List**](ValidationIssue.md) | Per-failure detail: which element failed and why, when the rule could determine it | [optional] [default to null] |

[[Back to Model list]](../README.md#documentation-for-models) [[Back to API list]](../README.md#documentation-for-api-endpoints) [[Back to README]](../README.md)

