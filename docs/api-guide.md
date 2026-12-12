# Supplier API guide

For anyone who calls the API. No SAP knowledge needed. The machine-readable contract is the [OpenAPI file](../api/openapi/supplier-api.yaml).
<!-- internal:start -->
How it works inside is in [architecture.md](architecture.md); how the API is handed to partners in [sharing-the-api.md](sharing-the-api.md). This guide is shipped to partners as the README of the package, without the blocks marked internal.
<!-- internal:end -->

## What it does

The API keeps the supplier master data of the ERP system (SAP S/4HANA): the companies and people you buy from.

| Call | Does | Answer |
|---|---|---|
| `GET /suppliers?name=&searchTerm=&supplierNumber=&category=&top=&skip=` | Search suppliers. All filters are optional and combined with AND. | `200` with a page of suppliers |
| `GET /suppliers/{id}` | Read one supplier with address, tax numbers, accounting and purchasing data. | `200` with the supplier |
| `POST /suppliers` | Create a supplier. | `201` with the supplier and a `Location` header |

Base address: `https://<tenant>/http/supplier-api/v1`. Requests and answers are JSON. Sign in with HTTP Basic (client ID and secret) or an OAuth 2.0 client-credentials token.

```
curl -u "$CLIENT_ID:$CLIENT_SECRET" "https://<tenant>/http/supplier-api/v1/suppliers?name=acme&top=5"
```

## The supplier in plain words

| Field | Meaning |
|---|---|
| `id` | The number of the supplier in the ERP system. Assigned on create. Use it to read the supplier. |
| `supplierNumber` | The account number accounting and purchasing use. Usually equal to `id`. Assigned a moment after the create, so it is missing in the answer to a create; read the supplier to get it. |
| `category` | `organization` (a company, give `name`) or `person` (give `firstName` and `lastName`). |
| `searchTerm` | A short keyword to find the supplier again. Stored in upper case. |
| `address` | One address. `city` and `country` (two letters, e.g. `US`) are required. |
| `taxNumbers` | Tax registrations. `type` says which kind (e.g. `DE0` German VAT number), `number` is the value. |
| `companyCodes` | Accounting data, one entry per legal entity (`companyCode`) that may post invoices of this supplier. `reconciliationAccount` is the ledger account the payables are collected on, `paymentTerms` the agreed terms (e.g. `NT30` = net 30 days). |
| `purchasingOrgs` | Purchasing data, one entry per purchasing department (`purchasingOrg`) that may order from this supplier, with the order `currency`. |
| `roles` | What the supplier may be used for: `FLVN00` = accounting, `FLVN01` = purchasing. Leave it out to get both. |
| `grouping` | Decides the number range of `id`. Leave it out. |

The smallest create needs a name and an address. Everything else is filled with the defaults of the installation:

```json
{ "name": "Acme Industrial Supplies Inc.", "address": { "city": "Palo Alto", "country": "US" } }
```

More request and answer examples are in the [examples](../api/examples) folder.
<!-- internal:start -->
What each create example defaults is explained in [architecture.md](architecture.md#create-what-is-defaulted-and-examples).
<!-- internal:end -->

## When something goes wrong

Every error has the same JSON body:

```json
{
  "error": {
    "code": "VALIDATION_FAILED",
    "message": "The supplier data is not valid. Correct the fields listed in details and send the request again.",
    "retryable": false,
    "correlationId": "AGk8Zr1mQwExampleMplId-00001",
    "details": [
      { "field": "name", "code": "REQUIRED", "message": "This field is required." },
      { "field": "address.country", "code": "INVALID_FORMAT", "message": "Use a two-letter ISO 3166-1 country code, for example US or DE." }
    ]
  }
}
```

| Part | Use |
|---|---|
| `code` | The reason, for programs. Stable. Decide on this, not on `message`. |
| `message` | What happened and what to do, for people. The wording may change. |
| `retryable` | `true`: sending the same request again later can succeed. `false`: it will fail again until something is changed. |
| `correlationId` | Identifies this one call. Also sent as the `X-Correlation-ID` response header, on successful calls too. Quote it to support. |
| `details` | Every single problem, not only the first. `field` is the path into your request (`address.country`, `companyCodes[0].companyCode`) or the name of the query parameter. |

### Reading the status code

| Status | Who has to act | Meaning |
|---|---|---|
| `400` `404` `405` `415` | You | The request is wrong. It was stopped by the API; the ERP system never saw it. |
| `422` | You | The request is well-formed, but the ERP system does not accept the data. Nothing was created. |
| `401` `403` | You | Your credentials are missing, wrong or not permitted. |
| `500` `502` | Support | The API or the ERP system failed. Your request is not the cause. |
| `503` `504` | Nobody, wait | The ERP system is down or too slow. Try again later if `retryable` is `true`. |

### Error codes

| Status | `code` | What happened | What to do | Retry |
|---|---|---|---|---|
| 400 | `VALIDATION_FAILED` | The supplier in a create is incomplete or wrong. | Correct every entry in `details`. | no |
| 400 | `INVALID_JSON` | The body of a create is empty or not a JSON object. | Send one JSON object. | no |
| 400 | `INVALID_QUERY` | A search parameter is unknown or has a wrong value. | Correct every entry in `details`. | no |
| 400 | `INVALID_ID` | The id in the address cannot be a supplier id. | Use 1 to 10 letters, digits, `_`, `-` or `.`. | no |
| 404 | `SUPPLIER_NOT_FOUND` | No supplier has this id, or the id belongs to a business partner that is not a supplier. | Check the id, or search for the supplier. | no |
| 404 | `RESOURCE_NOT_FOUND` | The address does not exist. | Use `/suppliers` or `/suppliers/{id}`. | no |
| 405 | `METHOD_NOT_ALLOWED` | The address exists, but not with this HTTP method (e.g. `DELETE`). | Use a method from the `Allow` header. | no |
| 415 | `UNSUPPORTED_MEDIA_TYPE` | The body of a create is not declared as JSON. | Send `Content-Type: application/json`. | no |
| 422 | `BACKEND_VALIDATION_FAILED` | The ERP system rejected the data, e.g. an account or payment term it does not know. | Correct the values named in `details`. If a message is unclear, ask the ERP team and quote `backendCode`. | no |
| 500 | `INTERNAL_ERROR` | A defect in the API. | Contact support with the `correlationId`. | no |
| 502 | `BACKEND_ERROR` | The ERP system failed or gave an answer the API does not understand. | Contact support with the `correlationId`. | no |
| 502 | `BACKEND_AUTHORIZATION_FAILED` | The API itself cannot sign in to the ERP system or lacks a permission there. Not your credentials. | Contact support with the `correlationId`. | no |
| 503 | `BACKEND_UNAVAILABLE` | The ERP system cannot be reached. | Wait for the seconds in the `Retry-After` header, then try again. | yes |
| 504 | `BACKEND_TIMEOUT` | The ERP system did not answer in time. | Read and search: try again. Create: see below. | read: yes, create: no |

New codes can be added. A program that meets a code it does not know should fall back to the status code.

`401` and `403` are answered by the platform before the API runs. Their body is not the JSON above and they carry no `correlationId`.

### Codes inside `details`

| `details[].code` | Meaning |
|---|---|
| `REQUIRED` | The field is missing or empty. |
| `INVALID_FORMAT` | The value has the wrong form, e.g. `Germany` instead of `DE`. |
| `INVALID_VALUE` | The value is not one of the allowed ones. |
| `INVALID_TYPE` | Wrong kind of value, e.g. text where a list is expected. |
| `TOO_LONG` | The text is longer than the ERP system can store. |
| `OUT_OF_RANGE` | The number is too small or too large. |
| `UNKNOWN_FIELD` | The field is not part of the supplier. Usually a typo. It is reported and not ignored, so a misspelled field cannot silently lose data. |
| `UNKNOWN_PARAMETER` | The query parameter is not supported. |
| `BACKEND_MESSAGE` | A message of the ERP system (`422` only). `backendCode` is its message number there. `field` is set when the API knows which field is meant. When the API rewords a message, the original is in `backendMessage`. |

### Retrying safely

- Reads and searches change nothing. Repeat them freely when `retryable` is `true`.
- A create is **not** repeatable after `504 BACKEND_TIMEOUT`: the ERP system may have created the supplier although the answer never arrived, so `retryable` is `false`. Search for the supplier first (give every create a `searchTerm` you can look for) and send the create again only if it is not there.
- After any other error on a create, nothing was created.

### Examples

One file per code in the [error examples](../api/examples/errors). They are generated from the implementation and checked by a test, so they show what the API really answers. `validation-failed-request.json` is the request that leads to `validation-failed.json`.

### Getting help

Send the `correlationId`, the `code` and the time of the call to the support contact of the API owner. With the `correlationId` the call can be found on the server side; nothing else is needed to identify it.
