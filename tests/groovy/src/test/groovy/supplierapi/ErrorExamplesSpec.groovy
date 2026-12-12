package supplierapi

import com.sap.gateway.ip.core.customdev.util.Message
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll

import static supplierapi.ScriptSupport.*

/**
 * The error examples in api/examples/errors are what the API really answers: each file is
 * compared with the output of the flow scripts for the situation it documents.
 *
 * After changing a message, rewrite the files instead of editing them by hand:
 *   ./gradlew test --tests '*ErrorExamplesSpec' -PupdateErrorExamples
 */
class ErrorExamplesSpec extends Specification {

    static final String LOG_ID = 'AGk8Zr1mQwExampleMplId-00001'

    @Shared
    Script prepare = script('PrepareRequest.groovy')

    @Shared
    Script respond = script('MapResponse.groovy')

    @Unroll
    def "example '#name' is the answer for: #situation (HTTP #status)"() {
        given:
        def file = new File(System.getProperty('apiExamples'), "errors/${name}.json")

        when:
        def msg = produce(name)
        def actual = new JsonSlurper().parseText(msg.getBody(String))
        if (System.getProperty('updateErrorExamples')) {
            file.setText(JsonOutput.prettyPrint(JsonOutput.toJson(actual)) + '\n', 'UTF-8')
        }

        then:
        msg.getHeaders().CamelHttpResponseCode == status
        msg.getHeaders().'X-Correlation-ID' == LOG_ID
        actual.error.code == code
        actual == new JsonSlurper().parseText(file.getText('UTF-8'))

        where:
        name                           | status | code                           | situation
        'validation-failed'            | 400    | 'VALIDATION_FAILED'            | 'create with wrong and misspelled fields'
        'invalid-json'                 | 400    | 'INVALID_JSON'                 | 'create with a body that is not JSON'
        'invalid-query'                | 400    | 'INVALID_QUERY'                | 'search with an unknown parameter and a page size that is too large'
        'invalid-id'                   | 400    | 'INVALID_ID'                   | 'read with an id that cannot exist'
        'resource-not-found'           | 404    | 'RESOURCE_NOT_FOUND'           | 'an address the API does not have'
        'supplier-not-found'           | 404    | 'SUPPLIER_NOT_FOUND'           | 'read of a supplier that does not exist'
        'method-not-allowed'           | 405    | 'METHOD_NOT_ALLOWED'           | 'DELETE on a supplier'
        'conflict'                     | 409    | 'CONFLICT'                     | 'two changes to one supplier at the same moment'
        'unsupported-media-type'       | 415    | 'UNSUPPORTED_MEDIA_TYPE'       | 'create with an XML body'
        'backend-validation-failed'    | 422    | 'BACKEND_VALIDATION_FAILED'    | 'create with values the ERP system does not know'
        'internal-error'               | 500    | 'INTERNAL_ERROR'               | 'a defect in the API'
        'backend-error'                | 502    | 'BACKEND_ERROR'                | 'the ERP system failed'
        'backend-authorization-failed' | 502    | 'BACKEND_AUTHORIZATION_FAILED' | 'the API cannot sign in to the ERP system'
        'backend-unavailable'          | 503    | 'BACKEND_UNAVAILABLE'          | 'the ERP system is down'
        'backend-timeout'              | 504    | 'BACKEND_TIMEOUT'              | 'the ERP system is too slow on a read'
        'backend-timeout-create'       | 504    | 'BACKEND_TIMEOUT'              | 'the ERP system is too slow on a create'
        'backend-timeout-update'       | 504    | 'BACKEND_TIMEOUT'              | 'the ERP system is too slow on a change'
    }

    private Message produce(String name) {
        switch (name) {
            case 'validation-failed':
                return call('POST', 'suppliers', '', example('errors/validation-failed-request.json'))
            case 'invalid-json':
                return call('POST', 'suppliers', '', '{"name": "Acme Industrial Supplies Inc."')
            case 'invalid-query':
                return call('GET', 'suppliers', 'country=US&top=500')
            case 'invalid-id':
                return call('GET', 'suppliers/ACME-INDUSTRIAL-SUPPLIES')
            case 'resource-not-found':
                return call('GET', 'vendors')
            case 'method-not-allowed':
                return call('DELETE', 'suppliers/1000123')
            case 'unsupported-media-type':
                return call('POST', 'suppliers', '', '<supplier/>', 'text/xml')
            case 'supplier-not-found':
                return answer('read', 404, '{"error":{"code":"/IWBEP/CM_MGW_RT/020","message":{"lang":"en","value":"Resource not found for segment \'A_BusinessPartnerType\'"}}}')
            case 'backend-validation-failed':
                return answer('create', 400, fixture('odata-error.json'))
            case 'backend-error':
                return answer('read', 500, '<html>Internal Server Error</html>')
            case 'backend-authorization-failed':
                return answer('read', 401, '<html>Logon failed</html>')
            case 'backend-unavailable':
                return answer('read', 503, '<html>Service unavailable</html>')
            case 'backend-timeout':
                return failed('read', new java.net.SocketTimeoutException('Read timed out'))
            case 'backend-timeout-create':
                return failed('create', new java.net.SocketTimeoutException('Read timed out'))
            case 'backend-timeout-update':
                return failed('update', new java.net.SocketTimeoutException('Read timed out'))
            case 'conflict':
                return answer('update', 412, '{"error":{"code":"/IWBEP/CM_MGW_RT/112","message":{"lang":"en","value":"Precondition failed"}}}')
            case 'internal-error':
                return failed('create', new NullPointerException('Cannot get property on null object'))
        }
        throw new IllegalArgumentException(name)
    }

    private Message call(String method, String path, String query = '', Object body = null, String contentType = null) {
        def msg = request(method, path, query, body)
        msg.setHeader('SAP_MessageProcessingLogID', LOG_ID)
        if (contentType) msg.setHeader('Content-Type', contentType)
        prepare.processData(msg)
    }

    private Message answer(String detail, int status, String body) {
        respond.processData(backendResponse(detail, status, body, [supplierId: '9999999', SAP_MessageProcessingLogID: LOG_ID]))
    }

    private Message failed(String detail, Throwable ex) {
        respond.handleException(backendResponse(detail, 0, '', [CamelExceptionCaught: ex, SAP_MessageProcessingLogID: LOG_ID]))
    }
}
