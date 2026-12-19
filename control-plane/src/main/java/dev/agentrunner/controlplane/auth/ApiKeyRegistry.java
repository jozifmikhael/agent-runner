package dev.agentrunner.controlplane.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

// Immutable after construction, so request threads share it without locking. Every startup
// failure names a property path and never a value: the value may be a pasted key.
@Component
public class ApiKeyRegistry {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyRegistry.class);

    private static final Pattern HASH_FORMAT = Pattern.compile("[0-9a-f]{64}");
    private static final String CLIENTS = "agent-runner.auth.clients";
    private static final String WORKERS = "agent-runner.auth.workers";

    private final List<Entry> entries;

    public ApiKeyRegistry(final AuthProperties properties) {
        var hashPaths = new HashMap<String, String>();
        var clientNamePaths = new HashMap<String, String>();
        var workerIdPaths = new HashMap<String, String>();
        var registered = new ArrayList<Entry>();

        for (var i = 0; i < properties.clients().size(); i++) {
            var client = properties.clients().get(i);
            var path = path(CLIENTS, i);
            requireNewHash(client.sha256(), path, hashPaths);
            requireNew(client.name(), path + ".name", clientNamePaths);
            registered.add(entry(client.sha256(), new ClientPrincipal(client.name())));
        }
        for (var i = 0; i < properties.workers().size(); i++) {
            var worker = properties.workers().get(i);
            var path = path(WORKERS, i);
            requireNewHash(worker.sha256(), path, hashPaths);
            requireNew(worker.workerId(), path + ".worker-id", workerIdPaths);
            registered.add(entry(worker.sha256(), new WorkerPrincipal(worker.workerId())));
        }
        entries = List.copyOf(registered);

        if (entries.isEmpty()) {
            log.warn("No API keys configured; every /api/v1 request will be refused");
        }
    }

    // Compares against every entry without returning early, so the time taken does not reveal
    // which entry matched or how many bytes of it did.
    public Optional<ApiPrincipal> resolve(final String key) {
        var presented = ApiKeys.sha256Hex(key).getBytes(StandardCharsets.UTF_8);
        ApiPrincipal match = null;
        for (var entry : entries) {
            if (MessageDigest.isEqual(presented, entry.hash())) {
                match = entry.principal();
            }
        }

        return Optional.ofNullable(match);
    }

    // The ids whose keys are configured, for listing workers that have never called in.
    public List<String> workerIds() {
        return entries.stream()
                .map(Entry::principal)
                .filter(WorkerPrincipal.class::isInstance)
                .map((principal) -> ((WorkerPrincipal) principal).workerId())
                .toList();
    }

    private static void requireNewHash(final String sha256, final String entryPath,
            final Map<String, String> seen) {
        var hashPath = entryPath + ".sha256";
        if (sha256 != null && ApiKeys.hasValidFormat(sha256)) {
            throw new IllegalStateException(hashPath + " holds an API key, not its SHA-256 hash");
        }
        if (sha256 == null || !HASH_FORMAT.matcher(sha256).matches()) {
            throw new IllegalStateException(hashPath + " must be 64 lowercase hex characters");
        }
        requireNew(sha256, hashPath, seen);
    }

    private static void requireNew(final String value, final String propertyPath,
            final Map<String, String> seen) {
        var first = seen.putIfAbsent(value, propertyPath);
        if (first != null) {
            throw new IllegalStateException(propertyPath + " duplicates " + first);
        }
    }

    private static String path(final String list, final int index) {
        return list + "[" + index + "]";
    }

    private static Entry entry(final String sha256, final ApiPrincipal principal) {
        return new Entry(sha256.getBytes(StandardCharsets.UTF_8), principal);
    }

    private record Entry(byte[] hash, ApiPrincipal principal) {
    }
}
