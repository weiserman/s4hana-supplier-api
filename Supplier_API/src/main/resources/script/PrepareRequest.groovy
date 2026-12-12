import com.sap.gateway.ip.core.customdev.util.Message
import groovy.json.JsonOutput
import groovy.json.JsonSlurper

/*
 * Supplier API - Prepare Request
 *
 * Turns the canonical REST call into a call to SAP API_BUSINESS_PARTNER (OData V2, JSON).
 *
 *   GET   suppliers          -> search  (A_BusinessPartner?$filter=Supplier ne '' and ...)
 *   GET   suppliers/{id}     -> read    (A_BusinessPartner('{id}')?$expand=...)
 *   POST  suppliers          -> create  (deep insert on A_BusinessPartner)
 *   PATCH suppliers/{id}     -> update  ($batch: one changeset with the differences)
 *
 * processData sets:
 *   property operation        write | query | reject             (router)
 *   property operationDetail  create | update | read | search    (used by MapResponse)
 *   property odataPath / odataQuery          the backend call (write: the second call)
 *   property tokenPath / tokenQuery          write only: the first call, which fetches the CSRF token
 *   property backendBody / updateRequest     create: deep insert body; update: the validated request
 *   property expectedSupplier                update, set by prepareWrite: the supplier with the change applied
 *   headers  CamelHttpUri, CamelHttpQuery, CamelHttpPath, CamelHttpMethod, Accept, Content-Type
 *
 * prepareWrite is the script function of the step between the two calls of a write. For a
 * create it puts the deep insert in place. For an update the first call has returned the
 * supplier as it is now; prepareWrite compares it with the request and builds the $batch.
 *
 * Invalid calls never reach the backend: operation = reject and the body already
 * holds the canonical error with CamelHttpResponseCode set. Every problem found is
 * reported at once, each with the field, a machine-readable code and a plain message.
 * The error format is documented in docs/api-guide.md.
 *
 * Configuration comes from exchange properties cfg* (Content Modifier "Load Configuration",
 * fed by externalized parameters).
 *
 * Keep this file Groovy 2.4 compatible (Cloud Integration runtime).
 */
def Message processData(Message message) {
    def headers = message.getHeaders()
    def cfg = readConfig(message.getProperties())

    def method = text(headers.get('CamelHttpMethod'), 'GET').toUpperCase()
    def segments = text(headers.get('CamelHttpPath'), '').split('/').findAll { it } as List
    def params = parseQuery(text(headers.get('CamelHttpQuery'), ''))

    def result
    if (segments.isEmpty() || segments[0] != 'suppliers' || segments.size() > 2) {
        result = error(404, 'RESOURCE_NOT_FOUND', 'This address does not exist. Available: /suppliers and /suppliers/{id}.')
    } else if (segments.size() == 2) {
        def rawId = segments[1].toString()
        if (method == 'GET') {
            result = prepareRead(rawId)
        } else if (method == 'PATCH') {
            result = isJson(headers.get('Content-Type')) ? prepareUpdate(rawId, message.getBody(String), cfg) : notJson()
        } else {
            result = notAllowed(method, '/suppliers/{id}', 'GET, PATCH')
        }
    } else if (method == 'GET') {
        result = prepareSearch(params, cfg)
    } else if (method == 'POST') {
        result = isJson(headers.get('Content-Type')) ? prepareCreate(message.getBody(String), cfg) : notJson()
    } else {
        result = notAllowed(method, '/suppliers', 'GET, POST')
    }

    apply(message, result, cfg)
    return message
}

// ---------------------------------------------------------------- routing targets

def prepareRead(String rawId) {
    def id = supplierId(rawId)
    if (id == null) {
        return invalidId()
    }
    return [
        operation: 'query',
        detail   : 'read',
        id       : id,
        path     : "A_BusinessPartner('" + id + "')",
        query    : ['$expand': readExpand(), '$format': 'json']
    ]
}

def prepareSearch(Map params, Map cfg) {
    def details = []
    def allowed = ['name', 'searchTerm', 'supplierNumber', 'category', 'top', 'skip']
    params.keySet().findAll { !(it in allowed) }.each {
        problem(details, it, 'UNKNOWN_PARAMETER', 'This query parameter is not supported. Supported: ' + allowed.join(', ') + '.')
    }

    def top = intParam(params, 'top', cfg.defaultPageSize, 1, cfg.maxPageSize, details)
    def skip = intParam(params, 'skip', 0, 0, Integer.MAX_VALUE, details)

    // Only business partners that are suppliers (CVI link exists).
    def filters = ["Supplier ne ''"]
    if (params.name) {
        filters << "substringof('" + quote(params.name) + "',BusinessPartnerFullName)"
    }
    if (params.searchTerm) {
        filters << "substringof('" + quote(params.searchTerm.toUpperCase()) + "',SearchTerm1)"
    }
    if (params.supplierNumber) {
        filters << "Supplier eq '" + quote(params.supplierNumber.toUpperCase()) + "'"
    }
    if (params.category) {
        def code = categoryCode(params.category)
        if (code) {
            filters << "BusinessPartnerCategory eq '" + code + "'"
        } else {
            problem(details, 'category', 'INVALID_VALUE', 'Use "organization" or "person".')
        }
    }

    if (details) {
        return error(400, 'INVALID_QUERY', 'One or more query parameters are not valid. See details.', details)
    }

    return [
        operation: 'query',
        detail   : 'search',
        path     : 'A_BusinessPartner',
        top      : top,
        skip     : skip,
        query    : [
            '$filter'     : filters.join(' and '),
            '$select'     : searchSelect(),
            '$expand'     : 'to_BusinessPartnerAddress',
            '$orderby'    : 'BusinessPartner',
            '$top'        : top.toString(),
            '$skip'       : skip.toString(),
            '$inlinecount': 'allpages',
            '$format'     : 'json'
        ]
    ]
}

def prepareCreate(String bodyText, Map cfg) {
    def req = parseObject(bodyText)
    if (req == null) {
        return error(400, 'INVALID_JSON', (bodyText ?: '').trim() ?
                'The request body is not valid JSON. Send one JSON object, for example {"name": "...", "address": {...}}.' :
                'The request body is empty. Send the supplier as one JSON object.')
    }

    def details = []
    unknownFields(req, supplierFields(), '', details)

    def category = text(req.category, 'organization').toLowerCase()
    if (!categoryCode(category)) {
        problem(details, 'category', 'INVALID_VALUE', 'Use "organization" or "person".')
    }
    if (category == 'person') {
        required(req.firstName, 'firstName', 40, details)
        required(req.lastName, 'lastName', 40, details)
    } else {
        required(req.name, 'name', 40, details)
        optional(req.name2, 'name2', 40, details)
    }
    optional(req.searchTerm, 'searchTerm', 20, details)
    optional(req.grouping, 'grouping', 4, details)
    if (req.language != null && !(text(req.language, '').trim() ==~ /[A-Za-z]{2}/)) {
        problem(details, 'language', 'INVALID_FORMAT', 'Use a two-letter ISO 639-1 language code, for example EN or DE.')
    }

    // roles omitted -> configured supplier roles. roles given -> exactly those.
    def roles = null
    if (req.roles != null) {
        def given = req.roles
        if (!(given instanceof List) || given.isEmpty()
                || given.any { !(it instanceof String) || !(it.trim() ==~ /[A-Za-z0-9]{1,6}/) }) {
            problem(details, 'roles', 'INVALID_VALUE',
                    'Use a list with at least one role key of 1 to 6 letters or digits, for example ["FLVN00", "FLVN01"], or leave the field out.')
        } else {
            roles = given.collect { it.trim().toUpperCase() }.unique()
        }
    }

    def address = req.address
    if (address == null) {
        problem(details, 'address', 'REQUIRED', 'This field is required. Give at least city and country.')
        address = [:]
    } else if (!(address instanceof Map)) {
        problem(details, 'address', 'INVALID_TYPE', 'Use an object with at least city and country.')
        address = [:]
    } else {
        unknownFields(address, addressFields(), 'address.', details)
        def country = text(address.country, '').trim()
        if (!country) {
            problem(details, 'address.country', 'REQUIRED', 'This field is required. Use a two-letter ISO 3166-1 country code, for example US or DE.')
        } else if (!(country ==~ /[A-Za-z]{2}/)) {
            problem(details, 'address.country', 'INVALID_FORMAT', 'Use a two-letter ISO 3166-1 country code, for example US or DE.')
        }
        required(address.city, 'address.city', 40, details)
        optional(address.street, 'address.street', 60, details)
        optional(address.houseNumber, 'address.houseNumber', 10, details)
        optional(address.postalCode, 'address.postalCode', 10, details)
        optional(address.region, 'address.region', 3, details)
    }

    def taxNumbers = checkTaxNumbers(req.taxNumbers, details)
    def companyCodes = req.companyCodes == null ? null : checkCompanyCodes(req.companyCodes, details)
    def purchasingOrgs = req.purchasingOrgs == null ? null : checkPurchasingOrgs(req.purchasingOrgs, false, details)

    if (details) {
        return invalidSupplier(details)
    }

    // ---- canonical -> A_BusinessPartner deep insert
    def bp = [:]
    bp.BusinessPartnerCategory = categoryCode(category)
    bp.BusinessPartnerGrouping = text(req.grouping, cfg.defaultGrouping)
    if (category == 'person') {
        bp.FirstName = req.firstName.toString().trim()
        bp.LastName = req.lastName.toString().trim()
    } else {
        bp.OrganizationBPName1 = req.name.toString().trim()
        put(bp, 'OrganizationBPName2', req.name2)
    }
    put(bp, 'SearchTerm1', req.searchTerm == null ? null : req.searchTerm.toString().toUpperCase())
    put(bp, 'CorrespondenceLanguage', upper(req.language))

    bp.to_BusinessPartnerRole = (roles ?: cfg.supplierRoles).collect { [BusinessPartnerRole: it] }

    def addr = [:]
    put(addr, 'Country', upper(address.country))
    put(addr, 'Region', upper(address.region))
    put(addr, 'CityName', address.city)
    put(addr, 'PostalCode', address.postalCode)
    put(addr, 'StreetName', address.street)
    put(addr, 'HouseNumber', address.houseNumber)
    put(addr, 'Language', upper(req.language))
    if (address.phone) {
        addr.to_PhoneNumber = [[PhoneNumber: address.phone.toString().trim(), IsDefaultPhoneNumber: true]]
    }
    if (address.email) {
        addr.to_EmailAddress = [[EmailAddress: address.email.toString().trim(), IsDefaultEmailAddress: true]]
    }
    bp.to_BusinessPartnerAddress = [addr]

    if (taxNumbers) {
        bp.to_BusinessPartnerTax = taxNumbers.collect {
            [BPTaxType: it.type.toString().trim().toUpperCase(), BPTaxNumber: it.number.toString().trim()]
        }
    }

    def supplier = [:]
    def companies = mapCompanies(companyCodes, cfg)
    def porgs = mapPurchasingOrgs(purchasingOrgs, cfg)
    if (companies) supplier.to_SupplierCompany = companies
    if (porgs) supplier.to_SupplierPurchasingOrg = porgs
    if (supplier) bp.to_Supplier = supplier

    return [operation: 'write', detail: 'create', path: 'A_BusinessPartner', query: [:], body: JsonOutput.toJson(bp)]
}

// Only what can be checked without knowing the supplier. What changes is worked out in
// prepareWrite, once the supplier has been read.
def prepareUpdate(String rawId, String bodyText, Map cfg) {
    def id = supplierId(rawId)
    if (id == null) {
        return invalidId()
    }
    def req = parseObject(bodyText)
    if (req == null) {
        return error(400, 'INVALID_JSON', (bodyText ?: '').trim() ?
                'The request body is not valid JSON. Send one JSON object with the fields to change, for example {"searchTerm": "..."}.' :
                'The request body is empty. Send the fields to change as one JSON object.')
    }

    def details = []
    unknownFields(req, supplierFields(), '', details)
    if (req.id != null && clean(req.id).toUpperCase() != id) {
        problem(details, 'id', 'INVALID_VALUE', 'The id in the body is not the id in the address. Leave it out or send the same id.')
    }
    notEmpty(req, 'name', 'name', 40, details)
    notEmpty(req, 'firstName', 'firstName', 40, details)
    notEmpty(req, 'lastName', 'lastName', 40, details)
    optional(req.name2, 'name2', 40, details)
    optional(req.searchTerm, 'searchTerm', 20, details)
    if (clean(req.language) && !(clean(req.language) ==~ /[A-Za-z]{2}/)) {
        problem(details, 'language', 'INVALID_FORMAT', 'Use a two-letter ISO 639-1 language code, for example EN or DE.')
    }
    if (req.roles != null && (!(req.roles instanceof List)
            || req.roles.any { !(it instanceof String) || !(it.trim() ==~ /[A-Za-z0-9]{1,6}/) })) {
        problem(details, 'roles', 'INVALID_VALUE',
                'Use a list of role keys of 1 to 6 letters or digits, for example ["FLVN01"], or leave the field out.')
    }

    def address = req.address
    if (address != null && !(address instanceof Map)) {
        problem(details, 'address', 'INVALID_TYPE', 'Use an object with the address fields to change.')
    } else if (address != null) {
        unknownFields(address, addressFields(), 'address.', details)
        notEmpty(address, 'city', 'address.city', 40, details)
        if (address.containsKey('country')) {
            def country = clean(address.country)
            if (!country) {
                problem(details, 'address.country', 'REQUIRED', 'This field cannot be emptied. Use a two-letter ISO 3166-1 country code, for example US or DE.')
            } else if (!(country ==~ /[A-Za-z]{2}/)) {
                problem(details, 'address.country', 'INVALID_FORMAT', 'Use a two-letter ISO 3166-1 country code, for example US or DE.')
            }
        }
        optional(address.street, 'address.street', 60, details)
        optional(address.houseNumber, 'address.houseNumber', 10, details)
        optional(address.postalCode, 'address.postalCode', 10, details)
        optional(address.region, 'address.region', 3, details)
    }

    checkTaxNumbers(req.taxNumbers, details)
    checkCompanyCodes(req.companyCodes, details)
    checkPurchasingOrgs(req.purchasingOrgs, true, details)

    if (details) {
        return invalidSupplier(details)
    }

    return [
        operation    : 'write',
        detail       : 'update',
        id           : id,
        path         : '$batch',
        query        : [:],
        tokenPath    : "A_BusinessPartner('" + id + "')",
        tokenQuery   : ['$expand': readExpand(), '$format': 'json'],
        updateRequest: JsonOutput.toJson(req)
    ]
}

def checkTaxNumbers(Object value, List details) {
    def list = listOf(value, 'taxNumbers', details)
    list.eachWithIndex { t, i ->
        unknownFields(t, ['type', 'number'], "taxNumbers[${i}].", details)
        required(t.type, "taxNumbers[${i}].type", 4, details)
        required(t.number, "taxNumbers[${i}].number", 60, details)
    }
    return list
}

def checkCompanyCodes(Object value, List details) {
    def list = listOf(value, 'companyCodes', details)
    list.eachWithIndex { c, i ->
        unknownFields(c, ['companyCode', 'reconciliationAccount', 'paymentTerms', 'paymentMethods',
                          'postingBlocked', 'markedForDeletion'], "companyCodes[${i}].", details)
        required(c.companyCode, "companyCodes[${i}].companyCode", 4, details)
    }
    return list
}

// emptyAllowed: on an update an empty currency means "clear it"; on a create it is a mistake.
def checkPurchasingOrgs(Object value, boolean emptyAllowed, List details) {
    def list = listOf(value, 'purchasingOrgs', details)
    list.eachWithIndex { p, i ->
        unknownFields(p, ['purchasingOrg', 'currency', 'paymentTerms', 'incoterms', 'incotermsLocation',
                          'purchasingBlocked', 'markedForDeletion'], "purchasingOrgs[${i}].", details)
        required(p.purchasingOrg, "purchasingOrgs[${i}].purchasingOrg", 4, details)
        def currency = clean(p.currency)
        if ((emptyAllowed ? currency : p.currency != null) && !(currency ==~ /[A-Za-z]{3}/)) {
            problem(details, "purchasingOrgs[${i}].currency", 'INVALID_FORMAT', 'Use a three-letter ISO 4217 currency code, for example USD or EUR.')
        }
    }
    return list
}

def invalidSupplier(List details) {
    return error(400, 'VALIDATION_FAILED',
            'The supplier data is not valid. Correct the fields listed in details and send the request again.', details)
}

def supplierFields() {
    return ['category', 'name', 'name2', 'firstName', 'lastName', 'searchTerm', 'language', 'grouping', 'roles',
            'address', 'taxNumbers', 'companyCodes', 'purchasingOrgs',
            // returned by a read; accepted and ignored so a read result can be sent back
            'id', 'supplierNumber', 'accountGroup', 'blocked']
}

def addressFields() {
    return ['street', 'houseNumber', 'postalCode', 'city', 'region', 'country', 'phone', 'email', 'addressId', 'language']
}

// companyCodes omitted -> one entry for the default company code (if configured).
// companyCodes: []     -> caller explicitly wants no company code data.
// Defaults (reconciliation account, payment terms) only apply to the default company code.
def mapCompanies(List companyCodes, Map cfg) {
    def input = companyCodes
    if (input == null) {
        input = cfg.defaultCompanyCode ? [[companyCode: cfg.defaultCompanyCode]] : []
    }
    return input.collect { c ->
        def code = c.companyCode.toString().trim().toUpperCase()
        def isDefault = code == cfg.defaultCompanyCode
        def out = [CompanyCode: code]
        put(out, 'ReconciliationAccount', c.reconciliationAccount ?: (isDefault ? cfg.defaultReconAccount : null))
        put(out, 'PaymentTerms', c.paymentTerms ?: (isDefault ? cfg.defaultCompanyPaymentTerms : null))
        put(out, 'PaymentMethodsList', c.paymentMethods)
        out
    }
}

def mapPurchasingOrgs(List purchasingOrgs, Map cfg) {
    def input = purchasingOrgs
    if (input == null) {
        input = cfg.defaultPurchasingOrg ? [[purchasingOrg: cfg.defaultPurchasingOrg]] : []
    }
    return input.collect { p ->
        def org = p.purchasingOrg.toString().trim().toUpperCase()
        def isDefault = org == cfg.defaultPurchasingOrg
        def out = [PurchasingOrganization: org]
        put(out, 'PurchaseOrderCurrency', upper(p.currency ?: (isDefault ? cfg.defaultCurrency : null)))
        put(out, 'PaymentTerms', p.paymentTerms ?: (isDefault ? cfg.defaultPurchasingPaymentTerms : null))
        put(out, 'IncotermsClassification', upper(p.incoterms))
        put(out, 'IncotermsLocation1', p.incotermsLocation)
        out
    }
}

// ---------------------------------------------------------------- message output

def apply(Message message, Map r, Map cfg) {
    message.setProperty('operation', r.operation)
    message.setProperty('operationDetail', r.detail ?: '')

    def cid = correlationId(message)
    if (cid) message.setHeader('X-Correlation-ID', cid)

    if (r.operation == 'reject') {
        // Same shape as the errors built in MapResponse.groovy.
        def err = [code: r.code, message: r.message, retryable: false]
        if (cid) err.correlationId = cid
        if (r.details) err.details = r.details
        message.setHeader('CamelHttpResponseCode', r.status)
        message.setHeader('Content-Type', 'application/json')
        if (r.allow) message.setHeader('Allow', r.allow)
        // Shown in message monitoring, so rejected calls can be found by their error code.
        message.setProperty('SAP_MessageProcessingLogCustomStatus', r.code)
        message.setBody(JsonOutput.toJson([error: err]))
        return
    }

    def serviceRoot = cfg.sapAddress + cfg.servicePath
    def query = buildQuery(r.query, cfg)

    message.setProperty('supplierId', r.id ?: '')
    message.setProperty('odataPath', r.path)
    message.setProperty('odataQuery', query)
    message.setProperty('pageTop', r.top == null ? '' : r.top.toString())
    message.setProperty('pageSkip', r.skip == null ? '' : r.skip.toString())

    // The sender's CamelHttp* headers would otherwise leak into the receiver call.
    message.setHeader('CamelHttpPath', '')
    message.setHeader('CamelHttpQuery', query)
    message.setHeader('CamelHttpMethod', 'GET')
    message.setHeader('Accept', 'application/json')
    message.setHeader('Accept-Encoding', 'identity')
    message.setBody('')

    if (r.operation == 'write') {
        // The first call fetches the CSRF token: from the service root for a create, with
        // the supplier as it is now for an update. "Prepare Write Request" (prepareWrite)
        // then builds the second call, a POST on odataPath.
        def tokenPath = r.tokenPath ?: ''
        def tokenQuery = buildQuery(r.tokenQuery, cfg)
        message.setProperty('tokenPath', tokenPath)
        message.setProperty('tokenQuery', tokenQuery)
        message.setProperty('backendBody', r.body ?: '')
        message.setProperty('updateRequest', r.updateRequest ?: '')
        message.setHeader('CamelHttpUri', serviceRoot + '/' + tokenPath)
        message.setHeader('CamelHttpQuery', tokenQuery)
        message.setHeader('Content-Type', 'application/json')
        message.setHeader('x-csrf-token', 'Fetch')
    } else {
        message.setHeader('CamelHttpUri', serviceRoot + '/' + r.path)
    }
}

// ---------------------------------------------------------------- second call of a write

// Script function of "Prepare Write Request", between the token call and the write call.
def Message prepareWrite(Message message) {
    def cfg = readConfig(message.getProperties())
    def detail = text(message.getProperty('operationDetail'), 'create')
    def path = text(message.getProperty('odataPath'), 'A_BusinessPartner')
    def body = text(message.getProperty('backendBody'), '')
    def contentType = 'application/json'
    def accept = 'application/json'

    if (detail == 'update') {
        def id = text(message.getProperty('supplierId'), '')
        def status = toInt(message.getHeaders().get('CamelHttpResponseCode'), 200)
        def raw = message.getBody(String) ?: ''
        def current = parseObject(raw)
        def d = (current != null && current.d instanceof Map) ? current.d : null
        def operations = []
        if (status >= 400 || d == null) {
            // The supplier could not be read: nothing is changed, and MapResponse answers
            // from this status. The batch below then only repeats the read.
            message.setProperty('preReadStatus', (status >= 400 ? status : 502).toString())
            message.setProperty('preReadBody', raw.length() > 20000 ? raw.substring(0, 20000) : raw)
        } else {
            message.setProperty('preReadStatus', '200')
            if (supplierNumber(d)) {
                operations = updateOperations(id, d, parseObject(text(message.getProperty('updateRequest'), '')) ?: [:], cfg)
            }
        }
        def boundary = 'batch_' + UUID.randomUUID().toString()
        // Nothing to write: the batch only reads the supplier, and that read is the answer.
        body = batchBody(boundary, operations,
                operations ? null : "A_BusinessPartner('" + key(id) + "')?" + '$expand=' + readExpand() + '&$format=json')
        if (operations) {
            // The backend saves a changeset asynchronously (COMMIT WORK without wait), so a read
            // right behind it still shows the old state. The answer is therefore the supplier
            // just read with the operations applied here.
            applyOperations(d, operations)
            message.setProperty('expectedSupplier', JsonOutput.toJson([d: d]))
        }
        contentType = 'multipart/mixed; boundary=' + boundary
        accept = 'multipart/mixed'
        // For support, visible in the message processing log.
        message.setProperty('updateOperations', operations.collect { it.method + ' ' + it.path }.join('\n'))
    }

    message.setHeader('CamelHttpUri', cfg.sapAddress + cfg.servicePath + '/' + path)
    message.setHeader('CamelHttpQuery', buildQuery([:], cfg))
    message.setHeader('CamelHttpPath', '')
    message.setHeader('CamelHttpMethod', 'POST')
    message.setHeader('Content-Type', contentType)
    message.setHeader('Accept', accept)
    message.setBody(body)
    return message
}

// The differences between the request and the supplier as it is now (d: A_BusinessPartner
// with the read expands), as operations of one changeset: [method, path, etag, body].
// Existing entries are changed (PATCH), missing ones added (POST). Nothing is removed,
// except a phone number or e-mail address that is sent empty.
def updateOperations(String id, Map d, Map req, Map cfg) {
    def ops = []
    def bpPath = "A_BusinessPartner('" + key(id) + "')"

    // ---- general data. Name fields that do not fit the category are ignored.
    def bp = [:]
    if (d.BusinessPartnerCategory == '1') {
        change(bp, 'FirstName', d.FirstName, req, 'firstName')
        change(bp, 'LastName', d.LastName, req, 'lastName')
    } else if (d.BusinessPartnerCategory == '2') {
        // A read returns the full name as name: sent back unchanged it is not a change.
        if (clean(req.name) != clean(d.BusinessPartnerFullName)) {
            change(bp, 'OrganizationBPName1', d.OrganizationBPName1, req, 'name')
        }
        change(bp, 'OrganizationBPName2', d.OrganizationBPName2, req, 'name2')
    }
    change(bp, 'SearchTerm1', d.SearchTerm1, req, 'searchTerm', true)
    change(bp, 'CorrespondenceLanguage', d.CorrespondenceLanguage, req, 'language', true)
    if (bp) ops << operation('PATCH', entityPath(d, bpPath), d, bp)

    // ---- roles: only added
    def roles = results(d.to_BusinessPartnerRole).collect { clean(it.BusinessPartnerRole).toUpperCase() }
    (req.roles instanceof List ? req.roles : []).collect { clean(it).toUpperCase() }.unique().findAll { it && !(it in roles) }.each {
        ops << operation('POST', bpPath + '/to_BusinessPartnerRole', null, [BusinessPartnerRole: it], d, 'to_BusinessPartnerRole')
    }

    // ---- address: the one a read returns
    if (req.address instanceof Map) {
        def a = req.address
        def addresses = results(d.to_BusinessPartnerAddress)
        def cur = addresses ? addresses[0] : null
        if (cur != null) {
            def addrPath = entityPath(cur, "A_BusinessPartnerAddress(BusinessPartner='" + key(id) + "',AddressID='" + key(cur.AddressID) + "')")
            def patch = [:]
            change(patch, 'StreetName', cur.StreetName, a, 'street')
            change(patch, 'HouseNumber', cur.HouseNumber, a, 'houseNumber')
            change(patch, 'PostalCode', cur.PostalCode, a, 'postalCode')
            change(patch, 'CityName', cur.CityName, a, 'city')
            change(patch, 'Region', cur.Region, a, 'region', true)
            change(patch, 'Country', cur.Country, a, 'country', true)
            if (patch) ops << operation('PATCH', addrPath, cur, patch)
            contact(ops, addrPath, cur, a, 'phone', 'A_AddressPhoneNumber', 'to_PhoneNumber', 'PhoneNumber', 'IsDefaultPhoneNumber')
            contact(ops, addrPath, cur, a, 'email', 'A_AddressEmailAddress', 'to_EmailAddress', 'EmailAddress', 'IsDefaultEmailAddress')
        } else {
            def addr = [:]
            put(addr, 'Country', upper(a.country))
            put(addr, 'Region', upper(a.region))
            put(addr, 'CityName', a.city)
            put(addr, 'PostalCode', a.postalCode)
            put(addr, 'StreetName', a.street)
            put(addr, 'HouseNumber', a.houseNumber)
            if (clean(a.phone)) addr.to_PhoneNumber = [[PhoneNumber: clean(a.phone), IsDefaultPhoneNumber: true]]
            if (clean(a.email)) addr.to_EmailAddress = [[EmailAddress: clean(a.email), IsDefaultEmailAddress: true]]
            if (addr) ops << operation('POST', bpPath + '/to_BusinessPartnerAddress', null, addr, d, 'to_BusinessPartnerAddress')
        }
    }

    // ---- tax numbers
    def taxes = results(d.to_BusinessPartnerTax)
    (req.taxNumbers instanceof List ? req.taxNumbers : []).each { t ->
        def type = clean(t.type).toUpperCase()
        def number = clean(t.number)
        def cur = taxes.find { clean(it.BPTaxType).toUpperCase() == type }
        if (cur == null) {
            ops << operation('POST', bpPath + '/to_BusinessPartnerTax', null, [BPTaxType: type, BPTaxNumber: number], d, 'to_BusinessPartnerTax')
        } else if (number != clean(cur.BPTaxNumber) && number != clean(cur.BPTaxLongNumber)) {
            ops << operation('PATCH', entityPath(cur, "A_BusinessPartnerTaxNumber(BusinessPartner='" + key(id) + "',BPTaxType='" + key(type) + "')"),
                    cur, [BPTaxNumber: number])
        }
    }

    // ---- company codes and purchasing organizations hang on the supplier number, not on the id
    def supplier = d.to_Supplier instanceof Map ? d.to_Supplier : [:]
    def supplierKey = key(supplierNumber(d))
    def supplierPath = "A_Supplier('" + supplierKey + "')"

    def companies = results(supplier.to_SupplierCompany)
    (req.companyCodes instanceof List ? req.companyCodes : []).each { c ->
        def code = clean(c.companyCode).toUpperCase()
        def cur = companies.find { clean(it.CompanyCode).toUpperCase() == code }
        if (cur == null) {
            ops << operation('POST', supplierPath + '/to_SupplierCompany', null, mapCompanies([c], cfg)[0], supplier, 'to_SupplierCompany')
        } else {
            def patch = [:]
            if (!sameNumber(c.reconciliationAccount, cur.ReconciliationAccount)) {
                change(patch, 'ReconciliationAccount', cur.ReconciliationAccount, c, 'reconciliationAccount')
            }
            change(patch, 'PaymentTerms', cur.PaymentTerms, c, 'paymentTerms')
            change(patch, 'PaymentMethodsList', cur.PaymentMethodsList, c, 'paymentMethods')
            if (patch) {
                ops << operation('PATCH', entityPath(cur, "A_SupplierCompany(Supplier='" + supplierKey + "',CompanyCode='" + key(code) + "')"), cur, patch)
            }
        }
    }

    def porgs = results(supplier.to_SupplierPurchasingOrg)
    (req.purchasingOrgs instanceof List ? req.purchasingOrgs : []).each { p ->
        def org = clean(p.purchasingOrg).toUpperCase()
        def cur = porgs.find { clean(it.PurchasingOrganization).toUpperCase() == org }
        if (cur == null) {
            ops << operation('POST', supplierPath + '/to_SupplierPurchasingOrg', null, mapPurchasingOrgs([p], cfg)[0], supplier, 'to_SupplierPurchasingOrg')
        } else {
            def patch = [:]
            change(patch, 'PurchaseOrderCurrency', cur.PurchaseOrderCurrency, p, 'currency', true)
            change(patch, 'PaymentTerms', cur.PaymentTerms, p, 'paymentTerms')
            change(patch, 'IncotermsClassification', cur.IncotermsClassification, p, 'incoterms', true)
            change(patch, 'IncotermsLocation1', cur.IncotermsLocation1, p, 'incotermsLocation')
            if (patch) {
                ops << operation('PATCH', entityPath(cur, "A_SupplierPurchasingOrg(Supplier='" + supplierKey + "',PurchasingOrganization='" + key(org) + "')"), cur, patch)
            }
        }
    }

    return ops
}

// Phone number or e-mail address of the address: the default entry, as in a read.
def contact(List ops, String addrPath, Map address, Map a, String field, String entitySet, String navigation, String valueKey, String defaultKey) {
    if (!a.containsKey(field)) return
    def value = clean(a[field])
    def list = results(address[navigation])
    def cur = list.find { it[defaultKey] == true } ?: (list ? list[0] : null)
    if (cur != null) {
        def path = entityPath(cur, entitySet + "(AddressID='" + key(cur.AddressID) + "',Person='" + key(cur.Person) +
                "',OrdinalNumber='" + key(cur.OrdinalNumber) + "')")
        if (!value) {
            ops << operation('DELETE', path, cur, null, address, navigation)
        } else if (value != clean(cur[valueKey])) {
            ops << operation('PATCH', path, cur, [(valueKey): value])
        }
    } else if (value) {
        ops << operation('POST', addrPath + '/' + navigation, null, [(valueKey): value, (defaultKey): true], address, navigation)
    }
}

// Puts a field into the patch if the request has it and it differs from the stored value.
def change(Map patch, String property, Object current, Map req, String field, boolean upperCase = false) {
    if (!req.containsKey(field)) return
    def value = clean(req[field])
    if (upperCase) value = value.toUpperCase()
    if (value != clean(current)) patch[property] = value
}

// The ETag of the entity as just read goes into If-Match, so a change made by somebody
// else between the read and the write is not overwritten.
// entity: what a PATCH or DELETE works on. parent and navigation: the list a POST adds to
// or a DELETE removes from. Both are only used by applyOperations.
def operation(String method, String path, Object entity, Map body, Map parent = null, String navigation = null) {
    def etag = (entity instanceof Map && entity.__metadata instanceof Map) ? entity.__metadata.etag : null
    return [method: method, path: path, etag: etag == null ? null : etag.toString(), body: body,
            entity: entity, parent: parent, navigation: navigation]
}

// Applies the operations to the document they were worked out from (d is changed in place):
// what the supplier looks like once the backend has saved the changeset.
def applyOperations(Map d, List operations) {
    def nameChanged = false
    operations.each { o ->
        if (o.method == 'PATCH' && o.entity instanceof Map) {
            o.entity.putAll(o.body)
            if (o.entity.is(d) && o.body.keySet().any { it in ['OrganizationBPName1', 'OrganizationBPName2', 'FirstName', 'LastName'] }) {
                nameChanged = true
            }
        } else if (o.method == 'DELETE' && o.parent != null) {
            entries(o.parent, o.navigation).remove((Object) o.entity)
        } else if (o.method == 'POST' && o.parent != null) {
            entries(o.parent, o.navigation) << o.body
        }
    }
    if (nameChanged) {
        // The backend derives the full name, which a read returns as name: both name lines or first and last name.
        def parts = d.BusinessPartnerCategory == '1' ? [d.FirstName, d.LastName] : [d.OrganizationBPName1, d.OrganizationBPName2]
        d.BusinessPartnerFullName = parts.collect { clean(it) }.findAll { it }.join(' ')
    }
}

// The list behind a navigation property, created when the document has none.
def entries(Map parent, String navigation) {
    def nav = parent[navigation]
    if (nav instanceof List) return nav
    if (nav instanceof Map && nav.results instanceof List) return nav.results
    def list = []
    parent[navigation] = [results: list]
    return list
}

// The key of an entity as the backend writes it (last segment of __metadata.uri), or built from the key fields.
def entityPath(Object entity, String fallback) {
    def uri = (entity instanceof Map && entity.__metadata instanceof Map) ? entity.__metadata.uri : null
    if (uri != null) {
        def s = uri.toString()
        def i = s.lastIndexOf('/')
        if (i >= 0 && i < s.length() - 1 && s.endsWith(')')) return s.substring(i + 1)
    }
    return fallback
}

// OData V2 $batch: one changeset (all or nothing) with the operations, or, when there is
// nothing to write, a read of the supplier (readPath).
def batchBody(String boundary, List operations, String readPath) {
    def nl = '\r\n'
    def sb = new StringBuilder()
    if (operations) {
        def changeset = 'changeset_' + boundary.substring(boundary.indexOf('_') + 1)
        sb << '--' << boundary << nl
        sb << 'Content-Type: multipart/mixed; boundary=' << changeset << nl << nl
        operations.each { o ->
            sb << '--' << changeset << nl
            sb << 'Content-Type: application/http' << nl
            sb << 'Content-Transfer-Encoding: binary' << nl << nl
            sb << o.method << ' ' << o.path << ' HTTP/1.1' << nl
            sb << 'Accept: application/json' << nl
            if (o.etag) sb << 'If-Match: ' << o.etag << nl
            if (o.body != null) {
                sb << 'Content-Type: application/json' << nl << nl
                sb << JsonOutput.toJson(o.body) << nl
            } else {
                sb << nl << nl
            }
        }
        sb << '--' << changeset << '--' << nl << nl
    }
    if (readPath) {
        sb << '--' << boundary << nl
        sb << 'Content-Type: application/http' << nl
        sb << 'Content-Transfer-Encoding: binary' << nl << nl
        sb << 'GET ' << readPath << ' HTTP/1.1' << nl
        sb << 'Accept: application/json' << nl << nl << nl
    }
    sb << '--' << boundary << '--' << nl
    return sb.toString()
}

def error(int status, String code, String msg, List details = null) {
    return [operation: 'reject', detail: 'reject', status: status, code: code, message: msg, details: details]
}

def notJson() {
    return error(415, 'UNSUPPORTED_MEDIA_TYPE', 'The request body must be JSON. Send the header "Content-Type: application/json".')
}

def invalidId() {
    return error(400, 'INVALID_ID', 'The supplier id is not valid. It has 1 to 10 characters: letters, digits, "_", "-" or ".".')
}

def notAllowed(String method, String resource, String allowed) {
    def r = error(405, 'METHOD_NOT_ALLOWED', "${method} is not supported on ${resource}. Supported: ${allowed}.".toString())
    r.allow = allowed
    return r
}

// One entry of error.details: which field, why (machine-readable), and what to do about it.
def problem(List details, Object field, String code, String msg) {
    details << [field: field.toString(), code: code, message: msg]
}

// A misspelled field would otherwise be ignored silently and a default used instead.
def unknownFields(Map object, List known, String prefix, List details) {
    object.keySet().findAll { !(it in known) }.each {
        problem(details, prefix + it, 'UNKNOWN_FIELD', 'This field is not part of the supplier format. Check the spelling.')
    }
}

// A missing Content-Type is tolerated; anything that is not JSON is not.
def isJson(Object contentType) {
    def ct = contentType == null ? '' : contentType.toString().trim().toLowerCase()
    return !ct || ct.contains('json')
}

// The message processing log ID: lets support find this call in message monitoring.
def correlationId(Message message) {
    def id = message.getHeaders().get('SAP_MessageProcessingLogID') ?: message.getProperty('SAP_MessageProcessingLogID')
    return id == null ? null : id.toString()
}

// ---------------------------------------------------------------- helpers

def readConfig(Map props) {
    def address = text(props.get('cfgSapAddress'), '')
    while (address.endsWith('/')) {
        address = address.substring(0, address.length() - 1)
    }
    def maxPage = toInt(props.get('cfgMaxPageSize'), 100)
    return [
        sapAddress                  : address,
        servicePath                 : text(props.get('cfgServicePath'), '/sap/opu/odata/sap/API_BUSINESS_PARTNER'),
        sapClient                   : text(props.get('cfgSapClient'), '').trim(),
        defaultGrouping             : text(props.get('cfgDefaultGrouping'), '').trim(),
        supplierRoles               : text(props.get('cfgSupplierRoles'), 'FLVN00,FLVN01').split(',').collect { it.trim() }.findAll { it },
        defaultCompanyCode          : text(props.get('cfgDefaultCompanyCode'), '').trim().toUpperCase(),
        defaultReconAccount         : text(props.get('cfgDefaultReconAccount'), '').trim(),
        defaultCompanyPaymentTerms  : text(props.get('cfgDefaultCompanyPaymentTerms'), '').trim(),
        defaultPurchasingOrg        : text(props.get('cfgDefaultPurchasingOrg'), '').trim().toUpperCase(),
        defaultCurrency             : text(props.get('cfgDefaultCurrency'), '').trim(),
        defaultPurchasingPaymentTerms: text(props.get('cfgDefaultPurchasingPaymentTerms'), '').trim(),
        maxPageSize                 : maxPage,
        defaultPageSize             : Math.min(20, maxPage)
    ]
}

def readExpand() {
    return ['to_BusinessPartnerAddress/to_EmailAddress',
            'to_BusinessPartnerAddress/to_PhoneNumber',
            'to_BusinessPartnerRole',
            'to_BusinessPartnerTax',
            'to_Supplier/to_SupplierCompany',
            'to_Supplier/to_SupplierPurchasingOrg'].join(',')
}

def searchSelect() {
    return ['BusinessPartner', 'Supplier', 'BusinessPartnerCategory', 'BusinessPartnerFullName',
            'BusinessPartnerGrouping', 'SearchTerm1', 'BusinessPartnerIsBlocked',
            'to_BusinessPartnerAddress'].join(',')
}

def buildQuery(Map query, Map cfg) {
    def parts = []
    if (cfg.sapClient) {
        parts << 'sap-client=' + encode(cfg.sapClient)
    }
    (query ?: [:]).each { k, v -> parts << k + '=' + encode(v.toString()) }
    return parts.join('&')
}

def encode(String value) {
    return URLEncoder.encode(value, 'UTF-8').replace('+', '%20')
}

def parseQuery(String raw) {
    def out = [:]
    raw.split('&').findAll { it }.each { pair ->
        def kv = pair.split('=', 2)
        def key = URLDecoder.decode(kv[0], 'UTF-8')
        def value = kv.length > 1 ? URLDecoder.decode(kv[1], 'UTF-8').trim() : ''
        if (value) out[key] = value
    }
    return out
}

def intParam(Map params, String name, int dflt, int min, int max, List details) {
    if (!params.containsKey(name)) return dflt
    try {
        def v = Integer.parseInt(params[name].toString())
        if (v < min || v > max) {
            problem(details, name, 'OUT_OF_RANGE', max == Integer.MAX_VALUE ?
                    "Use a whole number of ${min} or more.".toString() : "Use a whole number from ${min} to ${max}.".toString())
            return dflt
        }
        return v
    } catch (NumberFormatException ignored) {
        problem(details, name, 'INVALID_FORMAT', 'Use a whole number.')
        return dflt
    }
}

def listOf(Object value, String field, List details) {
    if (value == null) return []
    if (!(value instanceof List) || value.any { !(it instanceof Map) }) {
        problem(details, field, 'INVALID_TYPE', 'Use a list of objects.')
        return []
    }
    return value
}

// The supplier id of the address, or null if it cannot be one.
def supplierId(String rawId) {
    def id
    try {
        id = URLDecoder.decode(rawId, 'UTF-8').trim().toUpperCase()
    } catch (Exception ignored) {
        return null
    }
    return id ==~ /[A-Z0-9_.\-]{1,10}/ ? id : null
}

// The text as one JSON object, or null.
def parseObject(String bodyText) {
    try {
        def parsed = new JsonSlurper().parseText(bodyText ?: '')
        return parsed instanceof Map ? parsed : null
    } catch (Exception ignored) {
        return null
    }
}

// OData V2 navigation property: {results:[...]}, a plain list, deferred or missing.
def results(Object nav) {
    if (nav instanceof List) return nav
    if (nav instanceof Map && nav.results instanceof List) return nav.results
    return []
}

def supplierNumber(Map d) {
    return clean(d.Supplier) ?: clean(d.to_Supplier instanceof Map ? d.to_Supplier.Supplier : null)
}

def clean(Object value) {
    return value == null ? '' : value.toString().trim()
}

// Value of a key inside an OData path.
def key(Object value) {
    return encode(quote(clean(value)))
}

// Account numbers come back with or without leading zeros.
def sameNumber(Object a, Object b) {
    def x = clean(a)
    def y = clean(b)
    return x && x ==~ /\d+/ && y ==~ /\d+/ && x.replaceFirst(/^0+/, '') == y.replaceFirst(/^0+/, '')
}

// Update: a field that is sent must have a value.
def notEmpty(Map object, String name, String field, int maxLength, List details) {
    if (!object.containsKey(name)) return
    def value = object[name]
    if (value instanceof Map || value instanceof List) {
        problem(details, field, 'INVALID_TYPE', 'Use a text value.')
    } else if (!clean(value)) {
        problem(details, field, 'REQUIRED', 'This field cannot be emptied.')
    } else if (clean(value).length() > maxLength) {
        problem(details, field, 'TOO_LONG', "Use at most ${maxLength} characters.".toString())
    }
}

def required(Object value, String field, int maxLength, List details) {
    def s = value == null ? '' : value.toString().trim()
    if (value instanceof Map || value instanceof List) {
        problem(details, field, 'INVALID_TYPE', 'Use a text value.')
    } else if (!s) {
        problem(details, field, 'REQUIRED', 'This field is required.')
    } else if (s.length() > maxLength) {
        problem(details, field, 'TOO_LONG', "Use at most ${maxLength} characters.".toString())
    }
}

def optional(Object value, String field, int maxLength, List details) {
    if (value instanceof Map || value instanceof List) {
        problem(details, field, 'INVALID_TYPE', 'Use a text value.')
    } else if (value != null && value.toString().trim().length() > maxLength) {
        problem(details, field, 'TOO_LONG', "Use at most ${maxLength} characters.".toString())
    }
}

def put(Map target, String key, Object value) {
    if (value != null && value.toString().trim()) {
        target[key] = value.toString().trim()
    }
}

def categoryCode(Object category) {
    def c = category == null ? '' : category.toString().toLowerCase()
    return c == 'organization' ? '2' : (c == 'person' ? '1' : null)
}

def upper(Object value) {
    return value == null ? null : value.toString().trim().toUpperCase()
}

// OData string literal: single quotes are doubled.
def quote(Object value) {
    return value.toString().replace("'", "''")
}

def text(Object value, String dflt) {
    return value == null ? dflt : value.toString()
}

def toInt(Object value, int dflt) {
    try {
        return value == null || !value.toString().trim() ? dflt : Integer.parseInt(value.toString().trim())
    } catch (NumberFormatException ignored) {
        return dflt
    }
}
