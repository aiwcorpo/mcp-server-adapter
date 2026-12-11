package pl.aiwcorpo.mcp.connector;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The vectors of mcp-contracts on the classpath (the {@code test-vectors} artifact), one directory per rule. */
public final class ContractVectors {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** A vector file: its name without the extension and its content. */
    public record Vector(String name, JsonNode content) {

        @Override
        public String toString() {
            return name;
        }

        public JsonNode input() {
            return content.get("input");
        }

        public JsonNode expected() {
            return content.get("expected");
        }

        public String kind() {
            return content.path("kind").asString("");
        }
    }

    private ContractVectors() {
    }

    public static List<Vector> in(String directory) {
        try {
            Resource[] files = new PathMatchingResourcePatternResolver()
                    .getResources("classpath*:mcp-contracts/test-vectors/" + directory + "/*.json");
            return Arrays.stream(files).sorted(Comparator.comparing(Resource::getFilename)).map(ContractVectors::read).toList();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private static Vector read(Resource file) {
        try (InputStream stream = file.getInputStream()) {
            String name = file.getFilename();
            return new Vector(name.substring(0, name.length() - ".json".length()), JSON.readTree(stream));
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}
