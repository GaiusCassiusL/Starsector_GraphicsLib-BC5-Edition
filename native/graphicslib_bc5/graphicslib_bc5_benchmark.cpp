#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <iostream>
#include <vector>

#if defined(_WIN32)
#define NOMINMAX
#include <windows.h>
#include <psapi.h>
#else
#include <sys/resource.h>
#endif

#include "graphicslib_bc5_jni.cpp"

namespace {

constexpr int WIDTH = 2048;
constexpr int HEIGHT = 2048;
constexpr int ITERATIONS = 10;

std::size_t resident_bytes()
{
#if defined(_WIN32)
    PROCESS_MEMORY_COUNTERS counters{};
    return GetProcessMemoryInfo(GetCurrentProcess(), &counters, sizeof(counters))
            ? counters.PeakWorkingSetSize : 0;
#else
    rusage usage{};
    return getrusage(RUSAGE_SELF, &usage) == 0
            ? static_cast<std::size_t>(usage.ru_maxrss) * 1024 : 0;
#endif
}

void encode_all_mips(const std::vector<uint8_t>& input, std::vector<uint8_t>& output)
{
    std::vector<uint8_t> current = input;
    int width = WIDTH;
    int height = HEIGHT;
    std::size_t offset = 0;
    for (;;) {
        std::size_t bytes = 0;
        if (!level_bytes(width, height, bytes))
            throw std::runtime_error("size overflow");
        compress_level(current, width, height, output.data() + offset);
        offset += bytes;
        if (width == 1 && height == 1)
            break;
        const int next_width = std::max(1, width / 2);
        const int next_height = std::max(1, height / 2);
        std::vector<uint8_t> next;
        make_next_mip(current, width, height, next, next_width, next_height);
        current.swap(next);
        width = next_width;
        height = next_height;
    }
}

} // namespace

int main()
{
    std::vector<uint8_t> source(static_cast<std::size_t>(WIDTH) * HEIGHT * 4);
    for (int y = 0; y < HEIGHT; ++y) {
        for (int x = 0; x < WIDTH; ++x) {
            const std::size_t i = (static_cast<std::size_t>(y) * WIDTH + x) * 4;
            source[i] = static_cast<uint8_t>(x);
            source[i + 1] = static_cast<uint8_t>(y);
            source[i + 2] = 255;
            source[i + 3] = 255;
        }
    }
    std::size_t output_size = 0;
    if (!required_output_bytes(WIDTH, HEIGHT, MIP_FULL_CHAIN, output_size))
        return 1;
    std::vector<uint8_t> output(output_size);
    const auto first_start = std::chrono::steady_clock::now();
    encode_all_mips(source, output);
    const auto first_end = std::chrono::steady_clock::now();
    double steady_ms = 0;
    for (int i = 0; i < ITERATIONS; ++i) {
        const auto start = std::chrono::steady_clock::now();
        encode_all_mips(source, output);
        const auto end = std::chrono::steady_clock::now();
        steady_ms += std::chrono::duration<double, std::milli>(end - start).count();
    }
    std::cout << "{\n"
              << "  \"image\": \"" << WIDTH << "x" << HEIGHT << "\",\n"
              << "  \"iterations\": " << ITERATIONS << ",\n"
              << "  \"native_encode_first_run_ms\": "
              << std::chrono::duration<double, std::milli>(first_end - first_start).count() << ",\n"
              << "  \"native_encode_steady_mean_ms\": " << steady_ms / ITERATIONS << ",\n"
              << "  \"native_peak_resident_bytes\": " << resident_bytes() << ",\n"
              << "  \"bc5_payload_bytes\": " << output_size << ",\n"
              << "  \"configured_workers\": 1\n"
              << "}\n";
    return 0;
}
