#pragma once
#include <atomic>
#include <functional>
#include <memory>
#include <string>
#include <vector>

/** A chat model in a GGUF file. It remembers what it has read, so each new turn only costs its own words. Throws std::runtime_error. */
class StoryTeller {
public:
    struct Turn { std::string role, text; };

    /** [rearrange] makes reading faster, for a second copy of the model in memory. */
    StoryTeller(const std::string &path, int room, int threads, bool rearrange);
    ~StoryTeller();

    /** Writes the next turn, giving [on_text] each new piece, always in whole letters. */
    void reply(const std::vector<Turn> &turns, int longest, unsigned seed, const std::function<void(const std::string &)> &on_text);
    void stop() { stopped = true; }

private:
    struct Parts;
    std::unique_ptr<Parts> parts;
    std::atomic<bool> stopped{false};
};
