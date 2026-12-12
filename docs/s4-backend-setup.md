# S/4HANA backend setup

Rule: **no custom development in the backend.** The facade uses the SAP-delivered `API_BUSINESS_PARTNER` service; everything below is activation, configuration or authorization.

## Delivered defaults

The parameter defaults in `Supplier_API/src/main/resources/parameters.prop` fit an S/4HANA 2025 system with SAP demo data. For another system, change the parameters, not the scripts.

| Parameter | Default | What to check in your system |
|---|---|---|
| *SAP Address*, *SAP Client* | `https://s4hana.example.com:44300`, `100` | Placeholder: enter your own host, port and client. |
| *Default BP Grouping* | `BP03` | Must use an **internal** number range and map to a supplier account group (view `V_TBC001`). A grouping with an external range rejects a create without a number (message `R1/091`). |
| *Supplier BP Roles* | `FLVN00,FLVN01` | FI supplier and purchasing roles. |
| *Default Company Code*, *Default Reconciliation Account*, *Default Company Payment Terms* | `1710`, `21100000`, `NT30` | Account valid in the chart of accounts of the company code. |
| *Default Purchasing Org*, *Default Order Currency*, *Default Purchasing Payment Terms* | `1710`, `USD`, `0001` | |

Business partner number and supplier number can differ: the supplier account group may draw from its own number range. The API returns both (`id` and `supplierNumber`).

The read tests use supplier `USSU-VN42K` and company code `1710` from the SAP demo data; set `testSupplierId` and `testCompanyCode` in the Bruno environment file to a supplier of your system.

## Checklist for a new backend

1. **Service active**: `API_BUSINESS_PARTNER` activated in `/IWFND/MAINT_SERVICE` with a system alias; ICF node active.
2. **Technical user** (type System or Service) stored in Integration Suite as User Credentials (parameter *SAP Credential Name*, default `SAP_BP_USER`). Authorizations:
   - `S_SERVICE` for the OData service (gateway hub and backend service objects),
   - business partner: `B_BUPA_RLT` (roles `FLVN00`, `FLVN01`), `B_BUPA_GRP` (grouping), `B_BUPA_ATT` if authorization groups are used,
   - supplier: `F_LFA1_APP`, `F_LFA1_BUK`, `F_LFA1_GRP`, `M_LFM1_EKO` for the company codes and purchasing organizations in scope.
3. **CVI**: BP → supplier synchronization active; BP roles `FLVN00` / `FLVN01` mapped to the supplier role category; number assignment from BP grouping to supplier account group maintained (view `V_TBC001`).
4. **BP grouping** with an *internal* number range if callers should not supply numbers (parameter *Default BP Grouping*).
5. **Defaults**: reconciliation account valid in the chart of accounts of the default company code; payment terms and currency valid.
6. **Connectivity**: direct HTTPS (parameter *SAP Proxy Type* = `default`) or Cloud Connector (`sapcc` plus *SAP Location ID*), with the service path exposed.

## Checking a created supplier

Look up `BUT000` (BP), `BUT100` (roles), `CVI_VEND_LINK` (BP ↔ supplier), `LFA1`, `LFB1`, `LFM1`, or open the Fiori app *Maintain Business Partner*. Useful for the configuration above: `TB001` and `TBC001` (groupings and their account groups), `/IWFND/I_MED_SRH` (registered services).
