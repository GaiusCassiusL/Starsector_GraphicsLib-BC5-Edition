#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <iostream>
#include <string>
#include <vector>

// Keep the test in the encoder translation unit so it exercises the exact
// padding and mip code used by JNI without adding a public native API.
#include "graphicslib_bc5_jni.cpp"

namespace {

constexpr double UNIFORM_MAX_ANGLE_DEGREES = 1.0;
constexpr double GRADIENT_MAX_ANGLE_DEGREES = 18.0;
constexpr uint8_t CANARY = 0xa5;

uint8_t decode_bc4(const uint8_t* block, int pixel)
{
    const int endpoint0 = block[0];
    const int endpoint1 = block[1];
    uint64_t selectors = 0;
    for (int i = 0; i < 6; ++i)
        selectors |= static_cast<uint64_t>(block[2 + i]) << (8 * i);
    const int selector = static_cast<int>((selectors >> (3 * pixel)) & 7);
    if (selector == 0)
        return static_cast<uint8_t>(endpoint0);
    if (selector == 1)
        return static_cast<uint8_t>(endpoint1);
    if (endpoint0 > endpoint1)
        return static_cast<uint8_t>(((8 - selector) * endpoint0
                + (selector - 1) * endpoint1) / 7);
    if (selector < 6)
        return static_cast<uint8_t>(((6 - selector) * endpoint0
                + (selector - 1) * endpoint1) / 5);
    return selector == 6 ? 0 : 255;
}

double angular_error(const uint8_t* block, int pixel, const uint8_t* source)
{
    double dx = decode_bc4(block, pixel) / 127.5 - 1.0;
    double dy = decode_bc4(block + 8, pixel) / 127.5 - 1.0;
    double dz = std::sqrt(std::max(0.0, 1.0 - dx * dx - dy * dy));
    double sx = source[0] / 127.5 - 1.0;
    double sy = source[1] / 127.5 - 1.0;
    double sz = source[2] / 127.5 - 1.0;
    const double source_length = std::sqrt(sx * sx + sy * sy + sz * sz);
    sx /= source_length;
    sy /= source_length;
    sz /= source_length;
    const double decoded_length = std::sqrt(dx * dx + dy * dy + dz * dz);
    dx /= decoded_length;
    dy /= decoded_length;
    dz /= decoded_length;
    const double dot = std::clamp(dx * sx + dy * sy + dz * sz, -1.0, 1.0);
    return std::acos(dot) * 180.0 / 3.14159265358979323846;
}

std::vector<uint8_t> make_uniform(int width, int height)
{
    std::vector<uint8_t> result(static_cast<std::size_t>(width) * height * 4);
    for (std::size_t i = 0; i < result.size(); i += 4) {
        result[i] = 128;
        result[i + 1] = 128;
        result[i + 2] = 255;
        result[i + 3] = 255;
    }
    return result;
}

std::vector<uint8_t> make_gradient(int width, int height, bool transparent_border)
{
    std::vector<uint8_t> result(static_cast<std::size_t>(width) * height * 4);
    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            const double nx = -0.65 + 1.3 * x / std::max(1, width - 1);
            const double ny = -0.65 + 1.3 * y / std::max(1, height - 1);
            const double nz = std::sqrt(std::max(0.0, 1.0 - nx * nx - ny * ny));
            const std::size_t i = (static_cast<std::size_t>(y) * width + x) * 4;
            result[i] = encode_component(static_cast<float>(nx));
            result[i + 1] = encode_component(static_cast<float>(ny));
            result[i + 2] = encode_component(static_cast<float>(nz));
            result[i + 3] = transparent_border
                    && (x == 0 || y == 0 || x == width - 1 || y == height - 1) ? 0 : 255;
        }
    }
    return result;
}

void require(bool condition, const std::string& message)
{
    if (!condition) {
        std::cerr << "FAIL: " << message << '\n';
        std::exit(1);
    }
}

int full_mip_count(int width, int height)
{
    int count = 1;
    int dimension = std::max(width, height);
    while (dimension > 1) {
        dimension /= 2;
        ++count;
    }
    return count;
}

void run_case(const std::string& name, int width, int height,
        std::vector<uint8_t> source, double max_angle)
{
    std::size_t total = 0;
    require(required_output_bytes(width, height, MIP_FULL_CHAIN, total),
            name + " output size");
    std::vector<uint8_t> guarded(total + 2 * 64, CANARY);
    uint8_t* output = guarded.data() + 64;
    std::size_t offset = 0;
    int mip_width = width;
    int mip_height = height;
    int levels = 0;
    for (;;) {
        std::size_t bytes = 0;
        require(level_bytes(mip_width, mip_height, bytes), name + " level size");
        compress_level(source, mip_width, mip_height, output + offset);
        for (int y = 0; y < mip_height; ++y) {
            for (int x = 0; x < mip_width; ++x) {
                const int block_x = x / 4;
                const int block_y = y / 4;
                const int blocks_wide = (mip_width + 3) / 4;
                const uint8_t* block = output + offset
                        + (block_y * blocks_wide + block_x) * 16;
                const int pixel = (y % 4) * 4 + x % 4;
                const uint8_t* normal = source.data()
                        + (static_cast<std::size_t>(y) * mip_width + x) * 4;
                if (normal[3] != 0)
                    require(angular_error(block, pixel, normal) <= max_angle,
                            name + " angular threshold");
            }
        }
        offset += bytes;
        ++levels;
        if (mip_width == 1 && mip_height == 1)
            break;
        const int next_width = std::max(1, mip_width / 2);
        const int next_height = std::max(1, mip_height / 2);
        std::vector<uint8_t> next;
        make_next_mip(source, mip_width, mip_height, next, next_width, next_height);
        source.swap(next);
        mip_width = next_width;
        mip_height = next_height;
    }
    require(offset == total, name + " encoded every mip");
    require(std::all_of(guarded.begin(), guarded.begin() + 64,
            [](uint8_t value) { return value == CANARY; }), name + " leading guard");
    require(std::all_of(guarded.end() - 64, guarded.end(),
            [](uint8_t value) { return value == CANARY; }), name + " trailing guard");
    require(levels == full_mip_count(width, height), name + " mip count");
}

void test_odd_mip_uses_final_edges()
{
    std::vector<uint8_t> source = make_uniform(5, 5);
    for (std::size_t index = 3; index < source.size(); index += 4)
        source[index] = 0;
    const std::size_t final_pixel = (5 * 5 - 1) * 4;
    source[final_pixel] = 255;
    source[final_pixel + 1] = 128;
    source[final_pixel + 2] = 128;
    source[final_pixel + 3] = 255;

    std::vector<uint8_t> destination;
    make_next_mip(source, 5, 5, destination, 2, 2, 1);
    require(destination[3] == 0, "odd mip first footprint remains transparent");
    require(destination[12] >= 254, "odd mip includes final-edge normal");
    require(destination[15] >= 40 && destination[15] <= 42,
            "odd mip applies the wider tent footprint");
}

void test_endpoint_optimization()
{
    constexpr int width = 16;
    constexpr int height = 16;
    const std::vector<uint8_t> source = make_gradient(width, height, true);
    std::vector<uint8_t> rg(width * height * 2);
    for (int pixel = 0; pixel < width * height; ++pixel) {
        rg[pixel * 2] = source[pixel * 4];
        rg[pixel * 2 + 1] = source[pixel * 4 + 1];
    }
    rgba_surface surface{rg.data(), width, height, width * 2};
    std::vector<uint8_t> baseline(width * height);
    std::vector<uint8_t> optimized(width * height);
    CompressBlocksBC5(&surface, baseline.data());
    compress_level(source, width, height, optimized.data(), 1);

    double baseline_error = 0.0;
    double optimized_error = 0.0;
    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            const int source_index = (y * width + x) * 4;
            if (source[source_index + 3] == 0)
                continue;
            const int block_index = ((y / 4) * (width / 4) + x / 4) * 16;
            const int pixel = (y % 4) * 4 + x % 4;
            baseline_error += angular_error(
                    baseline.data() + block_index, pixel, source.data() + source_index);
            optimized_error += angular_error(
                    optimized.data() + block_index, pixel, source.data() + source_index);
        }
    }
    require(optimized_error < baseline_error,
            "optimized endpoints reduce visible angular error");
}

void test_parallel_normal_generation()
{
    constexpr int width = 1024;
    constexpr int height = 1024;
    std::vector<int32_t> source(static_cast<std::size_t>(width) * height);
    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            const uint32_t alpha = (x + y) % 11 == 0 ? 64U : 255U;
            source[static_cast<std::size_t>(y) * width + x] =
                    static_cast<int32_t>((alpha << 24) | ((x & 255) << 16)
                    | ((y & 255) << 8) | ((x + y) & 255));
        }
    }
    std::vector<uint8_t> single_threaded(source.size() * 4);
    std::vector<uint8_t> parallel(source.size() * 4);
    generate_normal_map(source.data(), width, height, single_threaded.data(), 1);
    generate_normal_map(source.data(), width, height, parallel.data(), configured_workers());
    require(parallel == single_threaded,
            "parallel normal generation matches single-threaded output");
    require(parallel[3] == 64 && parallel[7] == 255,
            "normal generation preserves source alpha");

    for (const auto& [thin_width, thin_height] :
            {std::pair<int, int>{1, 9}, std::pair<int, int>{9, 1}}) {
        std::vector<int32_t> thin_source(
                static_cast<std::size_t>(thin_width) * thin_height, 0xff808080U);
        std::vector<uint8_t> thin_output(thin_source.size() * 4);
        generate_normal_map(thin_source.data(), thin_width, thin_height,
                thin_output.data(), configured_workers());
        require(std::all_of(thin_output.begin(), thin_output.end(),
                [](uint8_t value) { return value != 0; }),
                "native normal generation handles one-pixel dimensions");
    }
}

} // namespace

int main()
{
    test_odd_mip_uses_final_edges();
    test_endpoint_optimization();
    test_parallel_normal_generation();
    run_case("odd-uniform-7x5", 7, 5, make_uniform(7, 5),
            UNIFORM_MAX_ANGLE_DEGREES);
    run_case("thin-transparent-1x9", 1, 9, make_gradient(1, 9, true),
            GRADIENT_MAX_ANGLE_DEGREES);
    run_case("odd-gradient-9x7", 9, 7, make_gradient(9, 7, false),
            GRADIENT_MAX_ANGLE_DEGREES);
    run_case("sharp-gradient-3x3", 3, 3, make_gradient(3, 3, true),
            GRADIENT_MAX_ANGLE_DEGREES);
    const std::vector<uint8_t> parallel_source = make_gradient(1024, 1024, false);
    std::vector<uint8_t> single_threaded(1024 * 1024);
    std::vector<uint8_t> parallel(1024 * 1024);
    compress_level(parallel_source, 1024, 1024, single_threaded.data(), 1);
    compress_level(parallel_source, 1024, 1024, parallel.data(), configured_workers());
    require(parallel == single_threaded, "parallel output matches single-threaded output");
    std::cout << "graphicslib_bc5_headless_test: PASS (4 images, all mips; "
              << "uniform <= " << UNIFORM_MAX_ANGLE_DEGREES
              << " deg, gradients <= " << GRADIENT_MAX_ANGLE_DEGREES << " deg)\n";
    return 0;
}
