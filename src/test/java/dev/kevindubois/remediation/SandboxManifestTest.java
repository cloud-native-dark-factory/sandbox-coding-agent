package dev.kevindubois.remediation;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the sandbox manifest structure — the security-critical contract.
 */
class SandboxManifestTest {

    private final ObjectMapper mapper = new JsonMapper();

    private final SandboxConfig config = new SandboxConfig(
            "ghcr.io/cloud-native-dark-factory/remediation-sandbox:opencode", "remediation", "opencode", "glm-5",
            "https://llm.example.com/v1", "remediation-agent", "llm_api_key",
            "remediation-agent", "github_token", 1800, false);

    private final RemediationRequest request = new RemediationRequest(
            "https://github.com/cloud-native-dark-factory/demo", "main", "CODE_BUG", "NPE in getStatus",
            "null dereference", "error rate spiked", "stack trace");

    @SuppressWarnings("unchecked")
    private Map<String, Object> podSpec(Map<String, Object> manifest) throws Exception {
        var roundTrip = mapper.readValue(mapper.writeValueAsString(manifest), Map.class);
        var spec = (Map<String, Object>) roundTrip.get("spec");
        var podTemplate = (Map<String, Object>) spec.get("podTemplate");
        return (Map<String, Object>) podTemplate.get("spec");
    }

    @Test
    void buildsHardenedSandboxManifest() throws Exception {
        var manifest = SandboxManifest.build("remediation-test", request, "fix the bug", config);
        var json = mapper.writeValueAsString(manifest);

        assertThat(json).contains("\"kind\":\"Sandbox\"");
        assertThat(manifest.get("apiVersion")).isEqualTo("agents.x-k8s.io/v1beta1");

        var spec = (Map<String, Object>) manifest.get("spec");
        assertThat(spec.get("shutdownPolicy")).isEqualTo("Delete");
        assertThat((String) spec.get("shutdownTime")).isNotBlank();

        var pod = podSpec(manifest);
        assertThat(pod.get("restartPolicy")).isEqualTo("Never");
        assertThat(pod.get("automountServiceAccountToken")).isEqualTo(false);

        var podSecurity = (Map<String, Object>) pod.get("securityContext");
        assertThat(podSecurity.get("runAsNonRoot")).isEqualTo(true);
        // no hardcoded fsGroup: restricted-v2 assigns one and rejects overrides
        assertThat(podSecurity).doesNotContainKey("fsGroup");

        // /tmp must be writable: the JVM, Maven and node all write there
        var volumes = (java.util.List<Map<String, Object>>) pod.get("volumes");
        assertThat(volumes.stream().map(v -> v.get("name")))
                .containsExactlyInAnyOrder("workspace", "agent-home", "tmp");
        assertThat(volumes).allSatisfy(v -> assertThat(v.get("emptyDir")).isNotNull());

        var containers = (java.util.List<Map<String, Object>>) pod.get("containers");
        assertThat(containers).hasSize(1);
        var container = containers.get(0);
        assertThat(container.get("image")).isEqualTo("ghcr.io/cloud-native-dark-factory/remediation-sandbox:opencode");

        var security = (Map<String, Object>) container.get("securityContext");
        assertThat(security.get("allowPrivilegeEscalation")).isEqualTo(false);
        assertThat(security.get("readOnlyRootFilesystem")).isEqualTo(true);

        var mounts = (java.util.List<Map<String, Object>>) container.get("volumeMounts");
        assertThat(mounts.stream().map(m -> m.get("mountPath")))
                .containsExactlyInAnyOrder("/workspace", "/home/sandbox", "/tmp");

        // both credentials must come from secret references, never literals,
        // with the secret name and key in the right fields
        var env = (java.util.List<Map<String, Object>>) container.get("env");
        var githubVar = env.stream().filter(e -> "GITHUB_TOKEN".equals(e.get("name"))).findFirst().orElseThrow();
        assertThat(githubVar).doesNotContainKey("value");
        var githubRef = (Map<String, Object>) ((Map<String, Object>) githubVar.get("valueFrom")).get("secretKeyRef");
        assertThat(githubRef.get("name")).isEqualTo("remediation-agent");
        assertThat(githubRef.get("key")).isEqualTo("github_token");

        var llmVar = env.stream().filter(e -> "LLM_API_KEY".equals(e.get("name"))).findFirst().orElseThrow();
        assertThat(llmVar).doesNotContainKey("value");
        var llmRef = (Map<String, Object>) ((Map<String, Object>) llmVar.get("valueFrom")).get("secretKeyRef");
        assertThat(llmRef.get("name")).isEqualTo("remediation-agent");
        assertThat(llmRef.get("key")).isEqualTo("llm_api_key");

        // the remediation prompt is passed through as an env var
        var prompt = env.stream().filter(e -> "REMEDIATION_PROMPT".equals(e.get("name"))).findFirst().orElseThrow();
        assertThat((String) prompt.get("value")).isEqualTo("fix the bug");
    }

    @Test
    void omitsBlankModel() throws Exception {
        var blankModel = new SandboxConfig("img", "remediation", "opencode", "", null, "s", "k", "secret", "key", 60, false);
        var manifest = SandboxManifest.build("remediation-test", request, "prompt", blankModel);

        var containers = (java.util.List<Map<String, Object>>) podSpec(manifest).get("containers");
        var env = (java.util.List<Map<String, Object>>) containers.get(0).get("env");
        assertThat(env.stream().map(e -> e.get("name"))).doesNotContain("MODEL");
    }
}
