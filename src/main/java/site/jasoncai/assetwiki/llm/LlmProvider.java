package site.jasoncai.assetwiki.llm;

public interface LlmProvider {

    String providerCode();

    boolean isAvailable();

    String statusDescription();

    WikiLlmModels.WikiCompileResult compileAsset(WikiLlmModels.WikiCompileContext context);

    WikiLlmModels.WikiQueryAnswer answerWithContext(WikiLlmModels.WikiQueryPrompt prompt);
}
