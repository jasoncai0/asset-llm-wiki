package site.jasoncai.assetwiki.llm;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import site.jasoncai.assetwiki.common.BizException;
import site.jasoncai.assetwiki.common.ErrorCode;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Provider 路由与运行时配置：按请求或默认值选择 deepseek / deterministic；
 * strictRemote=false 时 DeepSeek 未配置 Key 会自动回退确定性引擎，保证本地演示和测试可运行。
 */
@Component
public class LlmProviderRouter {

    private final DeepSeekLlmProvider deepSeekProvider;
    private final DeterministicLlmProvider deterministicProvider;
    private final boolean strictRemote;
    private final AtomicReference<String> activeDefaultProvider;

    public LlmProviderRouter(
            DeepSeekLlmProvider deepSeekProvider,
            DeterministicLlmProvider deterministicProvider,
            @Value("${asset-wiki.llm.default-provider:deepseek}") String defaultProvider,
            @Value("${asset-wiki.llm.strict-remote:false}") boolean strictRemote) {
        this.deepSeekProvider = deepSeekProvider;
        this.deterministicProvider = deterministicProvider;
        this.strictRemote = strictRemote;
        this.activeDefaultProvider = new AtomicReference<>(normalize(defaultProvider));
    }

    public LlmProvider resolve(String requestedProvider) {
        String target = (requestedProvider != null && !requestedProvider.isBlank())
                ? normalize(requestedProvider)
                : activeDefaultProvider.get();

        if ("deterministic".equals(target)) {
            return deterministicProvider;
        }
        if ("deepseek".equals(target)) {
            if (deepSeekProvider.isAvailable()) {
                return deepSeekProvider;
            }
            // 调用方显式指定 deepseek 且开启 strictRemote 时快速失败，不静默降级
            if (strictRemote) {
                throw new BizException(ErrorCode.LLM_PROVIDER_ERROR, deepSeekProvider.statusDescription());
            }
            // 未配置 DEEPSEEK_API_KEY 时回退确定性引擎，保证本地演示与测试可用
            return deterministicProvider;
        }
        throw new BizException(ErrorCode.BAD_REQUEST, "Unsupported LLM provider: " + target + " (supported: deepseek, deterministic)");
    }

    public void updateProviderSettings(String defaultProvider, String baseUrl, String apiKey, String model) {
        if (baseUrl != null || apiKey != null || model != null) {
            deepSeekProvider.updateRuntimeCredentials(baseUrl, apiKey, model);
        }
        if (defaultProvider != null && !defaultProvider.isBlank()) {
            String norm = normalize(defaultProvider);
            if (!"deepseek".equals(norm) && !"deterministic".equals(norm)) {
                throw new BizException(ErrorCode.BAD_REQUEST, "Supported providers: deepseek, deterministic");
            }
            activeDefaultProvider.set(norm);
        }
    }

    public Map<String, Object> getProviderStatus() {
        String configuredDefault = activeDefaultProvider.get();
        LlmProvider effective = resolve(configuredDefault);
        return Map.of(
                "configuredDefault", configuredDefault,
                "effectiveProvider", effective.providerCode(),
                "deepSeekAvailable", deepSeekProvider.isAvailable(),
                "deepSeekModel", deepSeekProvider.currentModel(),
                "deepSeekBaseUrl", deepSeekProvider.currentBaseUrl(),
                "deepSeekMaskedKey", deepSeekProvider.maskedKeyPreview(),
                "providers", List.of(
                        Map.of("code", "deepseek", "available", deepSeekProvider.isAvailable(), "status", deepSeekProvider.statusDescription()),
                        Map.of("code", "deterministic", "available", true, "status", deterministicProvider.statusDescription())
                )
        );
    }

    private static String normalize(String code) {
        return code == null ? "deepseek" : code.trim().toLowerCase();
    }
}
