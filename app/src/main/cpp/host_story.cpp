#include <chrono>
#include <iostream>

#include "story_teller.h"

/** For trying a roleplay model on a computer: story <gguf> <instructions> <message>... */
int main(int argc, char **argv) {
    if (argc < 4) return 2;
    StoryTeller teller(argv[1], 6144, 4, false);
    std::vector<StoryTeller::Turn> turns{{"system", argv[2]}};
    for (int i = 3; i < argc; i++) {
        turns.push_back({"user", argv[i]});
        std::string answer;
        int pieces = 0;
        const auto start = std::chrono::steady_clock::now();
        auto first = start;
        teller.reply(turns, 400, 7, [&](const std::string &t) { if (!pieces++) first = std::chrono::steady_clock::now(); answer += t; });
        const auto end = std::chrono::steady_clock::now();
        std::cout << "> " << argv[i] << "\n" << answer << "\n[first word after " << std::chrono::duration<double>(first - start).count() << " s, then "
                  << pieces / std::chrono::duration<double>(end - first).count() << " pieces a second]\n\n";
        turns.push_back({"assistant", answer});
    }
}
