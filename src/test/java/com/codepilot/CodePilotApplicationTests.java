package com.codepilot;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.responses.OpenAiResponsesChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest
class CodePilotApplicationTests {

	@Autowired
	private ChatModel chatModel;

	@Test
	@SuppressWarnings("deprecation")
	void contextLoadsWithResponsesModelConfigured() {
		assertThat(chatModel).isInstanceOf(OpenAiResponsesChatModel.class);
		assertThat(chatModel.getDefaultOptions().getModel()).isEqualTo("gpt-5.6-luna");
	}

}
