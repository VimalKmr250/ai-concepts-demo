package com.acme.ai.extraction;

import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;

import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.util.MimeTypeUtils;

import com.acme.ai.support.StubChatModel;
import com.acme.ai.support.TestFixtures;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Multimodal input: the invoice image is sent to the vision model, and the answer goes
 * through the same schema and validation as text extraction.
 */
class VisionExtractionTest {

	private static final String INVOICE_JSON = """
			{"vendor":"Northwind Office Supplies GmbH","invoiceNumber":"NW-2026-0412","invoiceDate":"2026-10-02",
			 "dueDate":null,"currency":"EUR",
			 "lineItems":[{"description":"Ergonomic chair","quantity":2,"unitPrice":250.00,"amount":500.00}],
			 "subtotal":500.00,"tax":95.00,"total":595.00}""";

	@Test
	void sendsTheImageToTheVisionModelAndValidatesTheResult() {
		StubChatModel model = new StubChatModel().reply(INVOICE_JSON);
		var service = new ExtractionService(TestFixtures.aiClients(model),
				Validation.buildDefaultValidatorFactory().getValidator(), TestFixtures.properties());
		byte[] png = { (byte) 0x89, 'P', 'N', 'G' };

		var result = service.extractInvoiceImage(png, MimeTypeUtils.IMAGE_PNG);

		assertThat(result.needsReview()).isFalse();
		assertThat(result.data().invoiceNumber()).isEqualTo("NW-2026-0412");
		var prompt = model.lastPrompt();
		assertThat(prompt.getOptions().getModel()).isEqualTo("vision-model");
		UserMessage user = prompt.getUserMessage();
		assertThat(user.getMedia()).singleElement().satisfies(m -> {
			assertThat(m.getMimeType()).isEqualTo(MimeTypeUtils.IMAGE_PNG);
			assertThat(m.getDataAsByteArray()).isEqualTo(png);
		});
	}

	@Test
	void retriesWithTheImageWhenTotalsDoNotMatch() {
		String wrong = INVOICE_JSON.replace("\"total\":595.00", "\"total\":559.00");
		StubChatModel model = new StubChatModel().reply(wrong).reply(INVOICE_JSON);
		var service = new ExtractionService(TestFixtures.aiClients(model),
				Validation.buildDefaultValidatorFactory().getValidator(), TestFixtures.properties());

		var result = service.extractInvoiceImage(new byte[] { 1, 2, 3 }, MimeTypeUtils.IMAGE_JPEG);

		assertThat(result.attempts()).hasSize(2);
		assertThat(result.needsReview()).isFalse();
		// the retry still carries the image, plus the rule that was broken
		var retry = model.lastPrompt().getUserMessage();
		assertThat(retry.getMedia()).hasSize(1);
		assertThat(retry.getText()).contains("violated these rules");
	}

}
