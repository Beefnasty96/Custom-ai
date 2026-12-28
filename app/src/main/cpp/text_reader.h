#pragma once
#include <string>
#include <vector>

/**
 * Turns a description into the numbers the video model paints from, with the T5 text encoder in the GGUF file at [path].
 * Gives one row of 4096 values for each piece of a word, and at most [limit] rows. Throws std::runtime_error.
 */
std::vector<float> read_text(const std::string &path, const std::string &text, int limit, int threads);
