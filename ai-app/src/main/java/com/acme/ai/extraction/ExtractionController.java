package com.acme.ai.extraction;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import org.springframework.http.MediaType;
import org.springframework.util.MimeType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.acme.ai.extraction.ExtractionService.ExtractionResult;

@RestController
@RequestMapping("/api/extract")
public class ExtractionController {

	private final ExtractionService extractionService;

	public ExtractionController(ExtractionService extractionService) {
		this.extractionService = extractionService;
	}

	@PostMapping("/invoice")
	public ExtractionResult<Invoice> invoice(@Valid @RequestBody ExtractionInput input) {
		return this.extractionService.extractInvoice(input.text());
	}

	/**
	 * Multimodal input: a scanned or photographed invoice, read by the vision model.
	 */
	@PostMapping(path = "/invoice-image", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
	public ExtractionResult<Invoice> invoiceImage(@RequestParam("file") MultipartFile file) throws java.io.IOException {
		MimeType type = MimeType.valueOf(file.getContentType() == null ? "application/octet-stream" : file.getContentType());
		if (!IMAGE_TYPES.contains(type.getType() + "/" + type.getSubtype())) {
			throw new IllegalArgumentException("Upload a PNG, JPEG or WebP image, not " + type);
		}
		return this.extractionService.extractInvoiceImage(file.getBytes(), type);
	}

	private static final java.util.Set<String> IMAGE_TYPES = java.util.Set.of("image/png", "image/jpeg", "image/webp");

	@PostMapping("/meeting-notes")
	public ExtractionResult<MeetingNotes> meetingNotes(@Valid @RequestBody ExtractionInput input) {
		return this.extractionService.extractMeetingNotes(input.text());
	}

	public record ExtractionInput(@NotBlank @Size(max = 12000) String text) {
	}

}
