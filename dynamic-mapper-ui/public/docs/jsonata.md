---
title: Defining a substitution using JSONata
---

:::note
New mappings use **Smart Function** by default. The **Substitution as JSONata Expression** transformation type is only
offered when **Expert Mode** is on in the Add Mapping dialog.
:::

A substitution is a rule that copies content from the source payload (usually your custom JSON payload) to the
target payload (Cumulocity JSON payload).
When defining substitutions, templates for the source and target payloads are used.
At runtime, these rules are applied to the actual payload received from your broker. To define a substitution:

1. Select a node in the source payload (e.g., `_TOPIC_LEVEL_[1]`).
2. Select a node in the target payload (e.g., `source.id`).
3. Press **Add substitution**.
4. The substitution is added to the table of existing substitutions.

JSONata is a query and transformation language for JSON. It supports path expressions, predicates,
functions, and aggregations. For simple mappings, you can use dot notation (e.g., `sensor.temperature`). For
complex transformations, explore [JSONata documentation](https://jsonata.org/).

At runtime, this substitution copies the value at `_TOPIC_LEVEL_[1]` to `source.id` in the target payload.

![Substitution annotation](../../../resources/image/Dynamic_Mapper_Mapping_Stepper_Substitution_Basic.png "Screenshot showing step 4 / tab Transformation for defining substitutions using JSONata.")

For more advanced mapping rules, e.g. extracting parts of a string for a name (40404-psid-device100-w2w2),
expressions in JSONata can be used. Type the expression into the source or target field of the substitution
editor. The label next to the preview shows whether the text is read as a **Path** or as a **JSONata expression**.

### Repair strategy {#jsonata-repair-strategy}

Every substitution has a **repair strategy** that controls what happens at runtime when the `pathTarget` doesn't
already exist in the target template, or the `pathSource` expression evaluates to a missing/null value or an array.

| Strategy | Description |
|---|---|
| `DEFAULT` | Process the substitution as defined, without any special handling. Use this only when `pathTarget` already exists as a literal key in the target template, using `DEFAULT` for a path that isn't already there causes a "Path not found" error at runtime. |
| `CREATE_IF_MISSING` | Create the target node if it doesn't already exist. Use this whenever `pathTarget` is a dynamic or computed segment that isn't a literal path in the target template (e.g. a key derived from source data, or any node that needs to be created at runtime). This is also required for every `_CONTEXT_DATA_.*` target, since those are never literal keys in the target template. |
| `REMOVE_IF_MISSING_OR_NULL` | Remove the target node entirely if the source evaluation returns undefined, null, or empty. Use this to omit a field from the output rather than writing a null/empty value into it. |
| `IGNORE` | Skip this substitution entirely if the source path evaluation is missing or null, the target node is left completely untouched (whatever was already in the template, e.g. a default value, stays as-is). If the source value is present, the substitution behaves like `DEFAULT`. |
| `USE_FIRST_VALUE_OF_ARRAY` | If the extracted source content is an array, use only its first element as the value. Only meaningful when **Expand as array** is switched off for this substitution, see below. |
| `USE_LAST_VALUE_OF_ARRAY` | If the extracted source content is an array, use only its last element as the value. Only meaningful when **Expand as array** is switched off for this substitution, see below. |

**Expand as array** controls what happens when a substitution's `pathSource` extracts an array from the source payload:

- **Switched on:** the array is expanded, the mapper generates one target document per array element, using the
  same target template for each. Use this for multi-value/multi-device messages, e.g. a single payload containing
  several measurements.
- **Switched off (default):** the array is not expanded into multiple documents. By default the whole array is
  written to `pathTarget` as-is; set the repair strategy to `USE_FIRST_VALUE_OF_ARRAY` or `USE_LAST_VALUE_OF_ARRAY`
  instead if you want to reduce it to a single scalar element.

Because expanding into multiple documents already uses every array element, the editor disables
`USE_FIRST_VALUE_OF_ARRAY` / `USE_LAST_VALUE_OF_ARRAY` whenever **Expand as array** is switched on for a substitution.

### How many Cumulocity requests one message produces {#substitution-cardinality}

Whether a source payload maps to one Cumulocity request or several depends on two independent things: how many
**devices** a substitution identifies, and how many **values** it extracts.

1. If the device-identifying substitution extracts a single value, e.g. `"device_101023"`, and every other
   substitution also extracts a single value, exactly **one** request is generated
   (**single-device-single-value**).
2. If the device-identifying substitution extracts an array with **Expand as array** switched on, e.g.
   `["device_101023", "device_101024"]`, one request is generated per device
   (**multi-device-single-value**, useful mainly for creating multiple devices from one payload).
3. If a *value* substitution (not the device identifier) extracts an array with **Expand as array** on, e.g.
   `[10.4, 20.9]`, one request is generated per array element, all for the same device
   (**single-device-multi-value**).
4. If both the device identifier and a value substitution extract arrays with **Expand as array** on, the two
   arrays are paired up element-by-element, element *i* of the device array with element *i* of the value array
   (**multi-device-multi-value**).

An object result is written to the target path as a JSON object, for example a complete measurement series such as `{"value": 435, "unit": "kWh"}`.

```mermaid
flowchart TD
    root(["Substitution results<br/>extracted from one source message"])

    root --> one["One device identified<br/>device: 'device_101023'"]
    root --> many["Multiple devices identified<br/>devices: 'device_101023', 'device_101024'"]

    one --> oneScalar["one value<br/>value: 10.4"]
    one --> oneArray["multiple values<br/>values: 10.4, 20.9<br/>expandArray"]
    many --> manyScalar["one value<br/>value: 10.4<br/>broadcast to every device"]
    many --> manyArray["multiple values<br/>values: 10.4, 20.9<br/>expandArray"]

    oneScalar --> r1["single-device-single-value<br/>cardinality 1<br/>device_101023 &rarr; 10.4"]
    oneArray --> r2["single-device-multi-value<br/>cardinality 2<br/>device_101023 &rarr; 10.4<br/>device_101023 &rarr; 20.9"]
    manyScalar --> r3["multi-device-single-value<br/>cardinality 2<br/>device_101023 &rarr; 10.4<br/>device_101024 &rarr; 10.4"]
    manyArray --> r4["multi-device-multi-value<br/>cardinality 2<br/>device_101023 &rarr; 10.4<br/>device_101024 &rarr; 20.9"]

    classDef result fill:#e8f0fa,stroke:#316ca8,stroke-width:2px;
    class r1,r2,r3,r4 result;

    classDef edge fill:#f3f3f3,stroke:#8a8a8a,color:#212121;
    classDef core fill:#fff7d6,stroke:#FFBE00,color:#212121;
    class root edge;
    class one,many core;
```

The number of requests generated from one message is its **cardinality**. It is driven by whichever substitution
extracted the most values; a substitution that produced only a single value is reused ("broadcast") for every
request, which is what makes single-device-multi-value and multi-device-single-value work without every
substitution needing to produce the same number of values.

If the device identifier produces fewer values than the largest substitution, the first device is repeated for
the extra requests.

Only a substitution with exactly one value is reused for every request. If another substitution returns more
than one value, but fewer than the cardinality (for example 2 values where 3 requests are created), its values
are not repeated. The requests it cannot fill follow its repair strategy: `IGNORE` keeps the value from the
target template, `REMOVE_IF_MISSING_OR_NULL` removes the field, and otherwise the field is set to the marker
`NOT_DEFINED`. A warning in the test result shows the gap.

### Expression errors

If an expression cannot be parsed, the whole message fails with an error that names the expression, the target path, and
the position of the syntax error. If an expression fails on the data of one message, for example a failed number
conversion, that substitution gets no value and a warning is added. The remaining substitutions still run. A path that
is missing in the payload is not an error. The substitution gets no value and the repair strategy decides the result.

### JSONata expression tips {#jsonata-tips}

- Escape a property name containing special characters with a backtick: the property `customer-1` becomes
  `` `customer-1` ``.
- Function chaining with `~>` is not supported by the JSONata evaluator used here, use function notation instead.
  The expression `Account.Product.(Price * Quantity) ~> $sum()` becomes
  `$sum(Account.Product.(Price * Quantity))`.
- To convert a UNIX timestamp to ISO date format: `$fromMillis($number(deviceTimestamp))`.
- To join a substring with a device identifier: `$join([$substring(txt, 5), "-", id])`.
