#include "text_reader.h"

#include <memory>
#include <stdexcept>

#include "llama.h"

std::vector<float> read_text(const std::string &path, const std::string &text, int limit, int threads) {
    llama_log_set([](ggml_log_level, const char *, void *) {}, nullptr);
    llama_backend_init();

    llama_model_params with = llama_model_default_params();
    with.n_gpu_layers = 0;
    // Rearranging the weights for speed would keep a second 2.9 GB copy in memory. Read from the file, Android can let go of them.
    with.use_extra_bufts = false;
    std::unique_ptr<llama_model, decltype(&llama_model_free)> model(llama_model_load_from_file(path.c_str(), with), llama_model_free);
    if (!model) throw std::runtime_error("The text model couldn't be opened.");
    const llama_vocab *vocab = llama_model_get_vocab(model.get());

    std::vector<llama_token> tokens(text.size() + 8);
    int count = llama_tokenize(vocab, text.c_str(), (int32_t) text.size(), tokens.data(), (int32_t) tokens.size(), true, false);
    if (count <= 0) throw std::runtime_error("The description couldn't be read.");
    tokens.resize(count);
    if (count > limit) {
        // The model expects an end mark, so a long description loses its last words instead.
        tokens.resize(limit);
        tokens.back() = llama_vocab_eos(vocab);
    }

    llama_context_params ask = llama_context_default_params();
    ask.n_ctx = ask.n_batch = ask.n_ubatch = limit;
    ask.n_threads = ask.n_threads_batch = threads;
    ask.embeddings = true;
    ask.pooling_type = LLAMA_POOLING_TYPE_NONE;
    std::unique_ptr<llama_context, decltype(&llama_free)> context(llama_init_from_model(model.get(), ask), llama_free);
    if (!context) throw std::runtime_error("There isn't enough memory for the text model.");

    llama_batch batch = llama_batch_init((int32_t) tokens.size(), 0, 1);
    for (size_t i = 0; i < tokens.size(); i++) {
        batch.token[i] = tokens[i];
        batch.pos[i] = (llama_pos) i;
        batch.n_seq_id[i] = 1;
        batch.seq_id[i][0] = 0;
        batch.logits[i] = true;
    }
    batch.n_tokens = (int32_t) tokens.size();
    const int failed = llama_encode(context.get(), batch);
    llama_batch_free(batch);
    const float *rows = failed ? nullptr : llama_get_embeddings(context.get());
    if (!rows) throw std::runtime_error("The text model stopped.");
    return {rows, rows + tokens.size() * llama_model_n_embd(model.get())};
}
