#include "story_teller.h"

#include <algorithm>
#include <stdexcept>

#include "llama.h"

struct StoryTeller::Parts {
    llama_model *model = nullptr;
    llama_context *context = nullptr;
    std::vector<llama_token> read;  // what the context holds

    ~Parts() {
        if (context) llama_free(context);
        if (model) llama_model_free(model);
    }
};

StoryTeller::StoryTeller(const std::string &path, int room, int threads, bool rearrange) : parts(new Parts) {
    llama_log_set([](ggml_log_level, const char *, void *) {}, nullptr);
    llama_backend_init();
    llama_model_params with = llama_model_default_params();
    with.n_gpu_layers = 0;
    with.use_extra_bufts = rearrange;
    parts->model = llama_model_load_from_file(path.c_str(), with);
    if (!parts->model) throw std::runtime_error("The roleplay model couldn't be opened.");

    llama_context_params ask = llama_context_default_params();
    ask.n_ctx = room;
    ask.n_batch = 512;
    ask.n_threads = ask.n_threads_batch = threads;
    // A smaller memory of the chat, which needs this kind of attention.
    ask.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_ENABLED;
    ask.type_k = ask.type_v = GGML_TYPE_Q8_0;
    ask.abort_callback = [](void *stop) { return static_cast<std::atomic<bool> *>(stop)->load(); };
    ask.abort_callback_data = &stopped;
    parts->context = llama_init_from_model(parts->model, ask);
    if (!parts->context) throw std::runtime_error("There isn't enough memory for the roleplay model.");
}

StoryTeller::~StoryTeller() = default;

/** How much of [text] is whole UTF-8 letters. A piece of a word can end in the middle of an emoji. */
static size_t whole(const std::string &text) {
    for (size_t back = 1; back <= 4 && back <= text.size(); back++) {
        const unsigned char c = text[text.size() - back];
        if ((c & 0xC0) == 0x80) continue;
        const size_t need = c >= 0xF0 ? 4 : c >= 0xE0 ? 3 : c >= 0xC0 ? 2 : 1;
        return need > back ? text.size() - back : text.size();
    }
    return text.size();
}

void StoryTeller::reply(const std::vector<Turn> &turns, int longest, unsigned seed, const std::function<void(const std::string &)> &on_text) {
    stopped = false;
    llama_context *context = parts->context;
    const llama_vocab *vocab = llama_model_get_vocab(parts->model);

    std::vector<llama_chat_message> chat;
    size_t size = 1024;
    for (const Turn &t : turns) { chat.push_back({t.role.c_str(), t.text.c_str()}); size += t.text.size() + 64; }
    const char *style = llama_model_chat_template(parts->model, nullptr);
    std::string prompt(size, '\0');
    const int length = llama_chat_apply_template(style ? style : "chatml", chat.data(), chat.size(), true, prompt.data(), (int32_t) prompt.size());
    if (length < 0 || length > (int) prompt.size()) throw std::runtime_error("This model's chat format isn't supported.");
    prompt.resize(length);

    std::vector<llama_token> tokens(prompt.size() + 16);
    const int count = llama_tokenize(vocab, prompt.c_str(), (int32_t) prompt.size(), tokens.data(), (int32_t) tokens.size(), true, true);
    if (count <= 0) throw std::runtime_error("The message couldn't be read.");
    tokens.resize(count);
    // Some templates write the start mark themselves.
    if (count > 1 && tokens[0] == llama_vocab_bos(vocab) && tokens[1] == tokens[0]) tokens.erase(tokens.begin());
    const int room = (int) llama_n_ctx(context);
    if ((int) tokens.size() + 64 > room) throw std::runtime_error("That's too long for the model. Use a shorter message or scene.");
    longest = std::min(longest, room - (int) tokens.size());

    // Keep what is the same as last time. The last token is always read again, for its outcome.
    std::vector<llama_token> &read = parts->read;
    size_t same = 0;
    while (same < read.size() && same + 1 < tokens.size() && read[same] == tokens[same]) same++;
    if (!llama_memory_seq_rm(llama_get_memory(context), 0, (llama_pos) same, -1)) { llama_memory_clear(llama_get_memory(context), true); same = 0; }
    read.resize(same);

    const auto take = [&](llama_token *from, int n) {
        const int failed = llama_decode(context, llama_batch_get_one(from, n));
        if (failed == 0) { read.insert(read.end(), from, from + n); return true; }
        // Only part of it may have been read.
        llama_memory_seq_rm(llama_get_memory(context), 0, (llama_pos) read.size(), -1);
        if (stopped) return false;
        throw std::runtime_error("The model stopped reading.");
    };
    for (size_t at = same; at < tokens.size();) {
        const int n = (int) std::min<size_t>(512, tokens.size() - at);
        if (stopped || !take(tokens.data() + at, n)) return;
        at += n;
    }

    std::unique_ptr<llama_sampler, decltype(&llama_sampler_free)> choose(llama_sampler_chain_init(llama_sampler_chain_default_params()), llama_sampler_free);
    // The settings the model's maker recommends, a little calmer.
    llama_sampler_chain_add(choose.get(), llama_sampler_init_top_k(50));
    llama_sampler_chain_add(choose.get(), llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 256, 1.1f, 0, 0));
    llama_sampler_chain_add(choose.get(), llama_sampler_init_min_p(0.075f, 1));
    llama_sampler_chain_add(choose.get(), llama_sampler_init_temp(1.1f));
    llama_sampler_chain_add(choose.get(), llama_sampler_init_dist(seed));

    std::string waiting;
    for (int i = 0; i < longest && !stopped; i++) {
        llama_token next = llama_sampler_sample(choose.get(), context, -1);
        if (llama_vocab_is_eog(vocab, next)) break;
        char piece[256];
        const int n = llama_token_to_piece(vocab, next, piece, sizeof piece, 0, false);
        if (n > 0) waiting.append(piece, n);
        const size_t ready = whole(waiting);
        if (ready) { on_text(waiting.substr(0, ready)); waiting.erase(0, ready); }
        if (!take(&next, 1)) break;
    }
}
