package supplierapi

import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll

import static supplierapi.ScriptSupport.*

class MapResponseSpec extends Specification {

    @Shared
    Script script = script('MapResponse.groovy')

    def "read maps an expanded business partner to the canonical supplier"() {
        when:
        def msg = script.processData(backendResponse('read', 200, fixture('bp-read.json')))
        def s = json(msg)

        then:
        msg.getHeaders().CamelHttpResponseCode == 200
        msg.getHeaders()['Content-Type'] == 'application/json'
        s.id == 'USSU-VN42K'
        s.supplierNumber == 'USSU-VN42K'
        s.category == 'organization'
        s.name == 'Supplier 42K'
        s.grouping == 'BPAB'
        s.accountGroup == 'SUPL'
        s.roles == ['FLVN00', 'FLVN01']
        s.blocked == [central: false, posting: false, purchasing: false, payment: false]
        s.address.city == 'Palo Alto'
        s.address.country == 'US'
        s.address.email == 'default@supplier42k.example'
        s.address.phone == '+1 650 555 0100'
        s.taxNumbers == [[type: 'US01', number: '12-3456789']]
        s.companyCodes == [[companyCode: '1710', reconciliationAccount: '21100000', paymentTerms: 'NT30',
                            postingBlocked: false, markedForDeletion: false]]
        s.purchasingOrgs == [[purchasingOrg: '1710', currency: 'USD', paymentTerms: '0001',
                              purchasingBlocked: false, markedForDeletion: false]]
        !s.containsKey('firstName')
    }

    def "read of a business partner that is not a supplier is a 404"() {
        given:
        def body = '{"d":{"BusinessPartner":"1000001","Supplier":"","BusinessPartnerCategory":"2"}}'

        when:
        def msg = script.processData(backendResponse('read', 200, body))

        then:
        msg.getHeaders().CamelHttpResponseCode == 404
        json(msg).error.code == 'SUPPLIER_NOT_FOUND'
    }

    def "search maps the result list with paging info"() {
        when:
        def msg = script.processData(backendResponse('search', 200, fixture('bp-search.json'), [pageTop: '2', pageSkip: '4']))
        def body = json(msg)

        then:
        msg.getHeaders().CamelHttpResponseCode == 200
        body.count == 2
        body.total == 248
        body.top == 2
        body.skip == 4
        body.items*.id == ['EWM10-SU01', 'EWM17-SU01']
        body.items[0].name == 'EWM-Lieferant 01'
        body.items[0].address.country == 'DE'
        body.items[1].blocked == false
    }

    def "create returns 201 with a Location header"() {
        when:
        def msg = script.processData(backendResponse('create', 201, fixture('bp-created.json')))
        def s = json(msg)

        then:
        msg.getHeaders().CamelHttpResponseCode == 201
        msg.getHeaders().Location == 'suppliers/1000123'
        msg.getHeaders()['x-csrf-token'] == ''
        s.id == '1000123'
        s.name == 'Acme Industrial Supplies Inc.'
        s.companyCodes*.companyCode == ['1710']
    }

    // ------------------------------------------------------------ backend answered with an error

    def "data the ERP system rejects is a 422 with every business message, without gateway noise"() {
        when:
        def msg = script.processData(backendResponse('create', 400, fixture('odata-error.json')))
        def error = json(msg).error

        then:
        msg.getHeaders().CamelHttpResponseCode == 422
        error.code == 'BACKEND_VALIDATION_FAILED'
        error.retryable == false
        error.message.contains('did not accept')
        error.details == [
            [code: 'BACKEND_MESSAGE', message: 'Reconciliation account 99999999 is not defined in company code 1710', backendCode: 'F2/163'],
            [code: 'BACKEND_MESSAGE', message: 'Enter a valid postal code', backendCode: 'R1/123']
        ]
    }

    def "a known backend message is put in plain words and tied to the request field"() {
        given:
        def body = '{"error":{"code":"R1/091","message":{"lang":"en","value":"Grouping BPAB has external number assignment. Please enter a valid number."},' +
                '"innererror":{"errordetails":[{"code":"R1/091","message":"Grouping BPAB has external number assignment. Please enter a valid number.","severity":"error"}]}}}'

        when:
        def msg = script.processData(backendResponse('create', 400, body))
        def details = json(msg).error.details

        then:
        msg.getHeaders().CamelHttpResponseCode == 422
        details.size() == 1
        details[0].field == 'grouping'
        details[0].code == 'BACKEND_MESSAGE'
        details[0].message.contains('automatic numbering')
        details[0].backendCode == 'R1/091'
        details[0].backendMessage.startsWith('Grouping BPAB')
    }

    def "a backend message without a message id is still passed on"() {
        given:
        def body = '{"error":{"code":"","message":{"lang":"en","value":"Country XX is not defined"}}}'

        when:
        def msg = script.processData(backendResponse('create', 400, body))
        def error = json(msg).error

        then:
        msg.getHeaders().CamelHttpResponseCode == 422
        error.details == [[code: 'BACKEND_MESSAGE', message: 'Country XX is not defined']]
    }

    def "a request the backend did not understand is our defect, not the caller's"() {
        given:
        def body = '{"error":{"code":"/IWFND/CM_CONSUMER/122","message":{"lang":"en","value":"The Data Services Request could not be understood due to malformed syntax"}}}'

        when:
        def msg = script.processData(backendResponse('search', 400, body))
        def error = json(msg).error

        then:
        msg.getHeaders().CamelHttpResponseCode == 502
        error.code == 'BACKEND_ERROR'
        !error.message.contains('malformed')
        !error.containsKey('details')
    }

    def "a missing supplier is a 404 that names the id"() {
        given:
        def body = '{"error":{"code":"/IWBEP/CM_MGW_RT/020","message":{"lang":"en","value":"Resource not found for segment \'A_BusinessPartnerType\'"}}}'

        when:
        def msg = script.processData(backendResponse('read', 404, body, [supplierId: '4711']))
        def error = json(msg).error

        then:
        msg.getHeaders().CamelHttpResponseCode == 404
        error.code == 'SUPPLIER_NOT_FOUND'
        error.message == "No supplier with id '4711' exists."
        !error.message.contains('A_BusinessPartnerType')
    }

    def "a business partner that is not a supplier is a 404 that says so"() {
        given:
        def body = '{"d":{"BusinessPartner":"4711","Supplier":"","BusinessPartnerCategory":"2"}}'

        when:
        def msg = script.processData(backendResponse('read', 200, body, [supplierId: '4711']))
        def error = json(msg).error

        then:
        msg.getHeaders().CamelHttpResponseCode == 404
        error.code == 'SUPPLIER_NOT_FOUND'
        error.message.contains('not set up as a supplier')
    }

    @Unroll
    def "a backend 404 on #detail means the service is not reachable under the configured path"() {
        when:
        def msg = script.processData(backendResponse(detail, 404, '<html>Not found</html>'))

        then:
        msg.getHeaders().CamelHttpResponseCode == 502
        json(msg).error.code == 'BACKEND_ERROR'

        where:
        detail << ['search', 'create']
    }

    @Unroll
    def "backend authorization problems (#status) are hidden behind a 502"() {
        when:
        def msg = script.processData(backendResponse('read', status, '<html>Logon failed</html>'))
        def error = json(msg).error

        then:
        msg.getHeaders().CamelHttpResponseCode == 502
        error.code == 'BACKEND_AUTHORIZATION_FAILED'
        error.retryable == false
        !error.message.contains('Logon')

        where:
        status << [401, 403]
    }

    @Unroll
    def "backend status #status on #detail becomes #code (#http), retryable #retryable"() {
        when:
        def msg = script.processData(backendResponse(detail, status, '<html>Internal details the caller must not see</html>'))
        def error = json(msg).error

        then:
        msg.getHeaders().CamelHttpResponseCode == http
        error.code == code
        error.retryable == retryable
        !error.message.contains('Internal details')
        (msg.getHeaders().'Retry-After' == '60') == (http == 503)

        where:
        status | detail   | http | code                  | retryable
        500    | 'read'   | 502  | 'BACKEND_ERROR'       | false
        503    | 'read'   | 503  | 'BACKEND_UNAVAILABLE' | true
        429    | 'search' | 503  | 'BACKEND_UNAVAILABLE' | true
        504    | 'search' | 504  | 'BACKEND_TIMEOUT'     | true
        408    | 'read'   | 504  | 'BACKEND_TIMEOUT'     | true
        504    | 'create' | 504  | 'BACKEND_TIMEOUT'     | false
    }

    def "a create that timed out warns that the supplier may exist"() {
        when:
        def msg = script.processData(backendResponse('create', 504, ''))

        then:
        json(msg).error.message.contains('may or may not have been created')
    }

    def "an unreadable success payload is a 502"() {
        when:
        def msg = script.processData(backendResponse('read', 200, '<feed/>'))

        then:
        msg.getHeaders().CamelHttpResponseCode == 502
        json(msg).error.code == 'BACKEND_ERROR'
    }

    def "errors carry the correlation id in body and header and a monitoring status"() {
        given:
        def msg = backendResponse('read', 500, '', [SAP_MessageProcessingLogID: 'AGdaMPLid123'])

        when:
        script.processData(msg)

        then:
        json(msg).error.correlationId == 'AGdaMPLid123'
        msg.getHeaders().'X-Correlation-ID' == 'AGdaMPLid123'
        msg.getProperty('SAP_MessageProcessingLogCustomStatus') == 'BACKEND_ERROR'
        json(msg).error.keySet() as List == ['code', 'message', 'retryable', 'correlationId']
    }

    def "a successful answer carries the correlation id header and no custom status"() {
        given:
        def msg = backendResponse('read', 200, fixture('bp-read.json'), [SAP_MessageProcessingLogID: 'AGdaMPLid123'])

        when:
        script.processData(msg)

        then:
        msg.getHeaders().CamelHttpResponseCode == 200
        msg.getHeaders().'X-Correlation-ID' == 'AGdaMPLid123'
        msg.getProperty('SAP_MessageProcessingLogCustomStatus') == null
    }

    // ------------------------------------------------------------ something threw (exception subprocess)

    @Unroll
    def "exception #ex.class.simpleName on #detail becomes #code (#http)"() {
        given:
        def msg = backendResponse(detail, 0, 'half-built request body', [CamelExceptionCaught: ex])

        when:
        script.handleException(msg)
        def error = json(msg).error

        then:
        msg.getHeaders().CamelHttpResponseCode == http
        msg.getHeaders().'Content-Type' == 'application/json'
        error.code == code
        error.retryable == retryable

        where:
        ex                                                                        | detail   | http | code                  | retryable
        new java.net.SocketTimeoutException('Read timed out')                     | 'read'   | 504  | 'BACKEND_TIMEOUT'     | true
        new RuntimeException('wrapped', new java.net.SocketTimeoutException('x')) | 'create' | 504  | 'BACKEND_TIMEOUT'     | false
        new java.util.concurrent.TimeoutException('Request timeout to s4 after 60000 ms') | 'search' | 504 | 'BACKEND_TIMEOUT' | true
        new RuntimeException('send failed', new java.net.ConnectException('Connection refused')) | 'read' | 503 | 'BACKEND_UNAVAILABLE' | true
        new java.net.UnknownHostException('s4.example.com')                       | 'search' | 503  | 'BACKEND_UNAVAILABLE' | true
        new javax.net.ssl.SSLHandshakeException('PKIX path building failed')      | 'read'   | 503  | 'BACKEND_UNAVAILABLE' | true
        new NullPointerException('Cannot get property x on null object')          | 'create' | 500  | 'INTERNAL_ERROR'      | false
    }

    def "an exception never leaks its text to the caller but is kept for support"() {
        given:
        def ex = new IllegalStateException('password=hunter2 at com.sap.internal.Foo', new RuntimeException('root cause'))
        def msg = backendResponse('read', 0, '', [CamelExceptionCaught: ex, SAP_MessageProcessingLogID: 'AGdaMPLid123'])

        when:
        script.handleException(msg)
        def body = msg.getBody(String)

        then:
        !body.contains('hunter2')
        !body.contains('com.sap')
        json(msg).error.correlationId == 'AGdaMPLid123'
        msg.getProperty('errorCause').contains('hunter2')
        msg.getProperty('errorCause').contains('root cause')
        msg.getProperty('SAP_MessageProcessingLogCustomStatus') == 'INTERNAL_ERROR'
    }

    def "an HTTP status carried by an exception is mapped like a backend answer"() {
        given:
        def msg = backendResponse('read', 0, '', [CamelExceptionCaught: new HttpFailure(401)])

        when:
        script.handleException(msg)

        then:
        msg.getHeaders().CamelHttpResponseCode == 502
        json(msg).error.code == 'BACKEND_AUTHORIZATION_FAILED'
    }

    def "the exception handler still answers when no exception is recorded"() {
        when:
        def msg = script.handleException(backendResponse('', 0, null))

        then:
        msg.getHeaders().CamelHttpResponseCode == 500
        json(msg).error.code == 'INTERNAL_ERROR'
    }

    /** Stands in for the HTTP adapter's exception, which exposes getStatusCode(). */
    static class HttpFailure extends RuntimeException {
        final int statusCode

        HttpFailure(int statusCode) {
            super('HTTP operation failed with statusCode: ' + statusCode)
            this.statusCode = statusCode
        }
    }
}
