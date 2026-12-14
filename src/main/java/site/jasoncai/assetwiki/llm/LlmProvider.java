package site.jasoncai.assetwiki.llm;

/** LLM 能力抽象：编译单个资产、基于渐进上下文回答问题；DeepSeek 与确定性引擎共用该接口。 */
public interface LlmProvider {

    String providerCode();

    boolean isAvailable();

    String statusDescription();

    WikiLlmModels.WikiCompileResult compileAsset(WikiLlmModels.WikiCompileContext context);

    WikiLlmModels.WikiQueryAnswer answerWithContext(WikiLlmModels.WikiQueryPrompt prompt);
}
