#include <fstream>
#include <iostream>

#include "text_reader.h"

int main(int argc, char **argv) {
    if (argc != 4) return 2;
    const std::vector<float> rows = read_text(argv[1], argv[2], 128, 4);
    std::ofstream(argv[3], std::ios::binary).write(reinterpret_cast<const char *>(rows.data()), (std::streamsize) (rows.size() * sizeof(float)));
    std::cout << rows.size() / 4096 << " rows\n";
}
