package pl.aiwcorpo.mcp.connector.config;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.util.unit.DataSize;

/**
 * What the connector needs to know about one foreign server: where it is, how its schemas are bounded and which tools are
 * exposed. A plain value type: the settings of a server arrive in the configuration the gateway pushes, never from the environment.
 */
public record ConnectorProperties(Foreign foreign, Limits limits, Tools tools) {

    /**
     * @param url                    base URL of the foreign server, without the MCP path
     * @param mcpPath                path of its streamable HTTP endpoint
     * @param authorizationFormat    the Authorization header sent with a call; {@code {credential}} is replaced with the value of the
     *                               user's credential (C3), so a server that wants {@code Bearer} or {@code Token} is a setting
     * @param discoveryAuthorization the Authorization header of the startup {@code tools/list}; empty sends none. It is not a credential
     *                               of anyone: some servers refuse any request without the header, but the list needs no access to the system
     * @param allowPlainHttp         http instead of https outside the {@code dev} profile, for a sidecar and its server on one private network
     * @param sslBundle              Spring SSL bundle with the CA that signed the foreign server (https only)
     */
    public record Foreign(URI url, String mcpPath,
                          String authorizationFormat,
                          String discoveryAuthorization,
                          Duration connectTimeout, Duration requestTimeout,
                          Duration startupWait, DataSize maxResponseSize,
                          boolean allowPlainHttp, String sslBundle) {
    }

    /**
     * Bounds the adapter puts on the schemas of the foreign server (CC-078, CC-123): the contract wants every string, list and
     * number limited and the foreign server states none of them.
     *
     * @param stringMaxLengthByProperty the limit of a text argument by its name, where the default is too small ({@code body}) or too large
     * @param descriptionMaxLength      the foreign description is text that reaches the model, so it is cut
     * @param propertyDescriptionMaxLength the same for the description of one argument
     * @param enumValueMaxLength        longest text in an {@code enum} or {@code const}; longer or containing forbidden characters refuses the tool
     * @param schemaMaxNodes            most nodes of one written-out schema, against a schema that grows exponentially through shared references
     * @param resultMaxChars            the text of a result is cut to this length
     */
    public record Limits(int stringMaxLength,
                         Map<String, Integer> stringMaxLengthByProperty,
                         int arrayMaxItems, long numberMinimum,
                         long numberMaximum, int descriptionMaxLength,
                         int propertyDescriptionMaxLength, int enumValueMaxLength,
                         int schemaMaxNodes, int resultMaxChars) {
    }

    /**
     * @param include     names (as the foreign server lists them) the adapter exposes; empty exposes every tool it can bound.
     *                    A second line of defence behind the foreign server's own switch, not instead of it
     * @param stripPrefix a prefix removed from the foreign names ({@code jira_}), so the tools keep the names a server of that system has
     */
    public record Tools(List<String> include, String stripPrefix) {
    }
}
