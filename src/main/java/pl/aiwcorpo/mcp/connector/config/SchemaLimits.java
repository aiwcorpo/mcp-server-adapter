package pl.aiwcorpo.mcp.connector.config;

import java.util.Map;

/**
 * Bounds the connector puts on the schemas of a foreign server: the contract wants every string, list and number limited and the foreign
 * server states none of them. They arrive in {@code schemaLimits} of the configuration, with {@code maxResultChars} from {@code limits}.
 *
 * @param stringMaxLengthByProperty    the limit of a text argument by its name, where the default is too small ({@code body}) or too large
 * @param descriptionMaxLength         the foreign description is text that reaches the model, so it is cut
 * @param propertyDescriptionMaxLength the same for the description of one argument
 * @param enumValueMaxLength           longest text in an {@code enum} or {@code const}; longer or containing forbidden characters refuses the tool
 * @param schemaMaxNodes               most nodes of one written-out schema, against a schema that grows exponentially through shared references
 * @param resultMaxChars               the text of a result is cut to this length
 */
public record SchemaLimits(int stringMaxLength,
                           Map<String, Integer> stringMaxLengthByProperty,
                           int arrayMaxItems, long numberMinimum,
                           long numberMaximum, int descriptionMaxLength,
                           int propertyDescriptionMaxLength, int enumValueMaxLength,
                           int schemaMaxNodes, int resultMaxChars) {
}
