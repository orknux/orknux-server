-- A provider of type GEMINI: Google's Gemini API, spoken to through Google's
-- own OpenAI-compatible surface (generativelanguage.googleapis.com/v1beta/openai).
-- A wider CHECK, so an older jar still starts.

ALTER TABLE model_provider DROP CONSTRAINT ck_model_provider_type;

ALTER TABLE model_provider
    ADD CONSTRAINT ck_model_provider_type
        CHECK (type IN ('OPENAI', 'ANTHROPIC', 'AZURE_OPENAI', 'OLLAMA', 'SYSTEM_ONE', 'LLAMA_CPP', 'STABLE_DIFFUSION_CPP',
                        'STABLE_DIFFUSION_WEBUI', 'GEMINI'));
