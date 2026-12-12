import com.sap.gateway.ip.core.customdev.util.Message
import groovy.json.JsonOutput
import groovy.json.JsonSlurper

/*
 * Supplier API - Prepare Request
 *
 * Turns the canonical REST call into a call to SAP API_BUSINESS_PARTNER (OData V2, JSON).
 *
 *   GET  suppliers          -> search  (A_BusinessPartner?$filter=Supplier ne '' and ...)
 *   GET  suppliers/{id}     -> read    (A_BusinessPartner('{id}')?$expand=...)
 *   POST suppliers          -> create  (deep insert on A_BusinessPartner)
 *
 * Sets:
 *   property operation        create | query | reject   (router)
 *   property operationDetail  create | read | search    (used by MapResponse)
 *   property odataPath / odataQuery / backendBody / createUri
 *   headers  CamelHttpUri, CamelHttpQuery, CamelHttpPath, CamelHttpMethod, Accept, Content-Type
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
        result = method == 'GET' ? prepareRead(segments[1].toString()) : notAllowed(method, '/suppliers/{id}', 'GET')
    } else if (method == 'GET') {
        result = prepareSearch(params, cfg)
    } else if (method == 'POST') {
        result = isJson(headers.get('Content-Type')) ? prepareCreate(message.getBody(String), cfg) :
                error(415, 'UNSUPPORTED_MEDIA_TYPE', 'The request body must be JSON. Send the header "Content-Type: application/json".')
    } else {
        result = notAllowed(method, '/suppliers', 'GET, POST')
    }

    apply(message, result, cfg)
    return message
}

// ---------------------------------------------------------------- routing targets

def prepareRead(String rawId) {
    def id = URLDecoder.decode(rawId, 'UTF-8').trim().toUpperCase()
    if (!(id ==~ /[A-Z0-9_.\-]{1,10}/)) {
        return error(400, 'INVALID_ID', 'The supplier id is not valid. It has 1 to 10 characters: letters, digits, "_", "-" or ".".')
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
    def req
    try {
        req = new JsonSlurper().parseText(bodyText ?: '')
    } catch (Exception ignored) {
        req = null
    }
    if (!(req instanceof Map)) {
        return error(400, 'INVALID_JSON', (bodyText ?: '').trim() ?
                'The request body is not valid JSON. Send one JSON object, for example {"name": "...", "address": {...}}.' :
                'The request body is empty. Send the supplier as one JSON object.')
    }

    def details = []
    unknownFields(req, ['category', 'name', 'name2', 'firstName', 'lastName', 'searchTerm', 'language', 'grouping', 'roles',
                        'address', 'taxNumbers', 'companyCodes', 'purchasingOrgs',
                        // returned by a read; accepted and ignored so a read result can be sent back
                        'id', 'supplierNumber', 'accountGroup', 'blocked'], '', details)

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
        unknownFields(address, ['street', 'houseNumber', 'postalCode', 'city', 'region', 'country', 'phone', 'email',
                                'addressId', 'language'], 'address.', details)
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

    def taxNumbers = listOf(req.taxNumbers, 'taxNumbers', details)
    taxNumbers.eachWithIndex { t, i ->
        unknownFields(t, ['type', 'number'], "taxNumbers[${i}].", details)
        required(t.type, "taxNumbers[${i}].type", 4, details)
        required(t.number, "taxNumbers[${i}].number", 60, details)
    }
    def companyCodes = req.companyCodes == null ? null : listOf(req.companyCodes, 'companyCodes', details)
    (companyCodes ?: []).eachWithIndex { c, i ->
        unknownFields(c, ['companyCode', 'reconciliationAccount', 'paymentTerms', 'paymentMethods',
                          'postingBlocked', 'markedForDeletion'], "companyCodes[${i}].", details)
        required(c.companyCode, "companyCodes[${i}].companyCode", 4, details)
    }
    def purchasingOrgs = req.purchasingOrgs == null ? null : listOf(req.purchasingOrgs, 'purchasingOrgs', details)
    (purchasingOrgs ?: []).eachWithIndex { p, i ->
        unknownFields(p, ['purchasingOrg', 'currency', 'paymentTerms', 'incoterms', 'incotermsLocation',
                          'purchasingBlocked', 'markedForDeletion'], "purchasingOrgs[${i}].", details)
        required(p.purchasingOrg, "purchasingOrgs[${i}].purchasingOrg", 4, details)
        if (p.currency != null && !(text(p.currency, '').trim() ==~ /[A-Za-z]{3}/)) {
            problem(details, "purchasingOrgs[${i}].currency", 'INVALID_FORMAT', 'Use a three-letter ISO 4217 currency code, for example USD or EUR.')
        }
    }

    if (details) {
        return error(400, 'VALIDATION_FAILED',
                'The supplier data is not valid. Correct the fields listed in details and send the request again.', details)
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

    return [operation: 'create', detail: 'create', path: 'A_BusinessPartner', query: [:], body: JsonOutput.toJson(bp)]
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

    if (r.operation == 'create') {
        // First call fetches the CSRF token from the service root; "Restore Create Request"
        // then switches to createUri / POST and puts backendBody back.
        message.setProperty('backendBody', r.body)
        message.setProperty('createUri', serviceRoot + '/A_BusinessPartner')
        message.setHeader('CamelHttpUri', serviceRoot + '/')
        message.setHeader('Content-Type', 'application/json')
        message.setHeader('x-csrf-token', 'Fetch')
    } else {
        message.setHeader('CamelHttpUri', serviceRoot + '/' + r.path)
    }
}

def error(int status, String code, String msg, List details = null) {
    return [operation: 'reject', detail: 'reject', status: status, code: code, message: msg, details: details]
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
