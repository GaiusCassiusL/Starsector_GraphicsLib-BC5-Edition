#include <jni.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <limits>
#include <new>
#include <thread>
#include <vector>

#include "ispc_texcomp.h"

namespace {

enum Status : jint {
    OK = 0,
    NULL_BUFFER = 1,
    NOT_DIRECT = 2,
    INVALID_DIMENSIONS = 3,
    INVALID_STRIDE = 4,
    SOURCE_TOO_SMALL = 5,
    DESTINATION_TOO_SMALL = 6,
    UNSUPPORTED_MIP_POLICY = 7,
    ARITHMETIC_OVERFLOW = 8,
    OUT_OF_MEMORY = 9,
    INTERNAL_ERROR = 10
};

constexpr jint MIP_BASE_ONLY = 0;
constexpr jint MIP_FULL_CHAIN = 1;
constexpr int MAX_DIMENSION = 16384;
constexpr unsigned int MAX_WORKERS = 8;
constexpr std::size_t PARALLEL_PIXEL_THRESHOLD = 512 * 512;
constexpr int OPTIMIZED_MIP_MIN_DIMENSION = 64;
constexpr int BLUR_RADIUS = 15;

unsigned int configured_workers()
{
    return std::max(1U, std::min(MAX_WORKERS, std::thread::hardware_concurrency()));
}

template<typename Function>
void parallel_rows(int rows, std::size_t pixels, unsigned int max_workers,
        const Function& function)
{
    const unsigned int workers = pixels >= PARALLEL_PIXEL_THRESHOLD
            ? std::min(max_workers, static_cast<unsigned int>(rows)) : 1U;
    if (workers <= 1) {
        function(0, rows);
        return;
    }

    std::vector<std::thread> threads;
    threads.reserve(workers - 1);
    try {
        for (unsigned int worker = 1; worker < workers; ++worker) {
            const int begin = rows * static_cast<int>(worker) / static_cast<int>(workers);
            const int end = rows * static_cast<int>(worker + 1) / static_cast<int>(workers);
            threads.emplace_back(function, begin, end);
        }
    } catch (...) {
        for (std::thread& thread : threads)
            thread.join();
        throw;
    }
    function(0, rows / static_cast<int>(workers));
    for (std::thread& thread : threads)
        thread.join();
}

bool checked_add(std::size_t a, std::size_t b, std::size_t& result)
{
    if (a > std::numeric_limits<std::size_t>::max() - b)
        return false;
    result = a + b;
    return true;
}

bool checked_multiply(std::size_t a, std::size_t b, std::size_t& result)
{
    if (a != 0 && b > std::numeric_limits<std::size_t>::max() / a)
        return false;
    result = a * b;
    return true;
}

bool level_bytes(int width, int height, std::size_t& bytes)
{
    std::size_t blocks;
    return checked_multiply(
            (static_cast<std::size_t>(width) + 3) / 4,
            (static_cast<std::size_t>(height) + 3) / 4, blocks)
            && checked_multiply(blocks, 16, bytes);
}

bool required_output_bytes(int width, int height, jint mip_policy, std::size_t& bytes)
{
    bytes = 0;
    for (;;) {
        std::size_t current;
        if (!level_bytes(width, height, current) || !checked_add(bytes, current, bytes))
            return false;
        if (mip_policy == MIP_BASE_ONLY || (width == 1 && height == 1))
            return true;
        width = std::max(1, width / 2);
        height = std::max(1, height / 2);
    }
}

uint8_t encode_component(float value)
{
    const float encoded = (value * 0.5f + 0.5f) * 255.0f;
    return static_cast<uint8_t>(std::lround(std::max(0.0f, std::min(255.0f, encoded))));
}

const std::array<double, BLUR_RADIUS + 1>& blur_kernel()
{
    static const std::array<double, BLUR_RADIUS + 1> kernel = [] {
        std::array<double, BLUR_RADIUS + 1> result{};
        double sum = 0.0;
        for (int index = 0; index <= BLUR_RADIUS; ++index) {
            const double denominator = static_cast<double>((index + 1) * (index + 1));
            result[index] = 1.0 / denominator;
            sum += index == 0 ? result[index] : result[index] * 2.0;
        }
        for (double& value : result)
            value /= sum;
        return result;
    }();
    return kernel;
}

void generate_normal_map(const int32_t* argb, int width, int height, uint8_t* output,
        unsigned int max_workers = configured_workers())
{
    const std::size_t pixel_count = static_cast<std::size_t>(width) * height;
    std::vector<double> height_map(pixel_count);
    std::vector<double> row_luminosity(height);
    std::vector<double> row_weight(height);
    const auto extract_rows = [&](int begin, int end) {
        for (int y = begin; y < end; ++y) {
            double luminosity_sum = 0.0;
            double weight_sum = 0.0;
            for (int x = 0; x < width; ++x) {
                const std::size_t pixel = static_cast<std::size_t>(y) * width + x;
                const uint32_t value = static_cast<uint32_t>(argb[pixel]);
                const int alpha_byte = static_cast<int>(value >> 24);
                const double alpha = alpha_byte / 255.0;
                const double red = ((value >> 16) & 0xff) / 255.0 * alpha;
                const double green = ((value >> 8) & 0xff) / 255.0 * alpha;
                const double blue = (value & 0xff) / 255.0 * alpha;
                const double luminosity = std::sqrt(
                        0.299 * red * red + 0.587 * green * green + 0.114 * blue * blue);
                height_map[pixel] = std::clamp(luminosity, 0.0, 1.0);
                output[pixel * 4 + 3] = static_cast<uint8_t>(alpha_byte);
                luminosity_sum += height_map[pixel];
                weight_sum += alpha;
            }
            row_luminosity[y] = luminosity_sum;
            row_weight[y] = weight_sum;
        }
    };
    parallel_rows(height, pixel_count, max_workers, extract_rows);

    double average_luminosity = 0.0;
    double pixel_weight = 0.0;
    for (int y = 0; y < height; ++y) {
        average_luminosity += row_luminosity[y];
        pixel_weight += row_weight[y];
    }
    if (pixel_weight > 1.0e-6)
        average_luminosity /= pixel_weight;
    const double height_exponent = average_luminosity > 1.0e-6
            ? std::log(0.5) / std::log(average_luminosity) : 1.0;

    const auto exponent_rows = [&](int begin, int end) {
        for (int y = begin; y < end; ++y) {
            double sum = 0.0;
            for (int x = 0; x < width; ++x) {
                const std::size_t pixel = static_cast<std::size_t>(y) * width + x;
                height_map[pixel] = std::pow(height_map[pixel], height_exponent);
                sum += height_map[pixel];
            }
            row_luminosity[y] = sum;
        }
    };
    parallel_rows(height, pixel_count, max_workers, exponent_rows);
    average_luminosity = 0.0;
    for (double row_sum : row_luminosity)
        average_luminosity += row_sum;
    if (pixel_weight > 1.0e-6)
        average_luminosity /= pixel_weight;

    std::vector<double> row_contrast(height);
    const auto contrast_rows = [&](int begin, int end) {
        for (int y = begin; y < end; ++y) {
            double sum = 0.0;
            for (int x = 0; x < width; ++x) {
                const std::size_t pixel = static_cast<std::size_t>(y) * width + x;
                const double alpha = output[pixel * 4 + 3] / 255.0;
                const double deviation = height_map[pixel] - average_luminosity;
                sum += deviation * deviation * alpha;
            }
            row_contrast[y] = sum;
        }
    };
    parallel_rows(height, pixel_count, max_workers, contrast_rows);
    double rms_contrast = 0.0;
    for (double row_sum : row_contrast)
        rms_contrast += row_sum;
    double height_multiplier = 1.0;
    if (pixel_weight > 1.0e-6) {
        rms_contrast = std::sqrt(rms_contrast / pixel_weight);
        if (rms_contrast > 1.0e-6)
            height_multiplier = (std::sqrt(3.0) / 6.0) / rms_contrast;
    }
    const double height_bias = 0.5 - average_luminosity * height_multiplier;

    const auto shape_rows = [&](int begin, int end) {
        for (int y = begin; y < end; ++y) {
            const double y_ratio = height == 1 ? 0.5
                    : static_cast<double>((height - 1) - y) / (height - 1);
            const double longitudinal_fade = std::sqrt(1.0 - std::abs(y_ratio - 0.5));
            for (int x = 0; x < width; ++x) {
                const double x_ratio = width == 1 ? 0.5
                        : static_cast<double>((width - 1) - x) / (width - 1);
                const double cross_fade = std::sqrt(
                        1.0 - 1.75 * std::abs(x_ratio - 0.5)) * longitudinal_fade;
                const std::size_t pixel = static_cast<std::size_t>(y) * width + x;
                height_map[pixel] = (((height_map[pixel] * height_multiplier + height_bias)
                        * cross_fade) + (cross_fade - 0.25)) / 1.75;
            }
        }
    };
    parallel_rows(height, pixel_count, max_workers, shape_rows);

    const auto& kernel = blur_kernel();
    std::vector<double> blurred(pixel_count);
    const auto horizontal_rows = [&](int begin, int end) {
        for (int y = begin; y < end; ++y) {
            const std::size_t row = static_cast<std::size_t>(y) * width;
            for (int x = 0; x < width; ++x) {
                double value = height_map[row + x] * kernel[0];
                if (x >= BLUR_RADIUS && x + BLUR_RADIUS < width) {
                    for (int offset = 1; offset <= BLUR_RADIUS; ++offset)
                        value += (height_map[row + x - offset]
                                + height_map[row + x + offset]) * kernel[offset];
                } else {
                    for (int offset = 1; offset <= BLUR_RADIUS; ++offset) {
                        value += height_map[row + std::max(0, x - offset)] * kernel[offset];
                        value += height_map[row + std::min(width - 1, x + offset)]
                                * kernel[offset];
                    }
                }
                blurred[row + x] = value;
            }
        }
    };
    parallel_rows(height, pixel_count, max_workers, horizontal_rows);

    const auto vertical_rows = [&](int begin, int end) {
        for (int y = begin; y < end; ++y) {
            for (int x = 0; x < width; ++x) {
                const std::size_t pixel = static_cast<std::size_t>(y) * width + x;
                double value = blurred[pixel] * kernel[0];
                if (y >= BLUR_RADIUS && y + BLUR_RADIUS < height) {
                    for (int offset = 1; offset <= BLUR_RADIUS; ++offset)
                        value += (blurred[pixel - static_cast<std::size_t>(offset) * width]
                                + blurred[pixel + static_cast<std::size_t>(offset) * width])
                                * kernel[offset];
                } else {
                    for (int offset = 1; offset <= BLUR_RADIUS; ++offset) {
                        value += blurred[static_cast<std::size_t>(
                                std::max(0, y - offset)) * width + x] * kernel[offset];
                        value += blurred[static_cast<std::size_t>(
                                std::min(height - 1, y + offset)) * width + x]
                                * kernel[offset];
                    }
                }
                height_map[pixel] = value;
            }
        }
    };
    parallel_rows(height, pixel_count, max_workers, vertical_rows);

    const auto normal_rows = [&](int begin, int end) {
        constexpr float dz = 0.133333f;
        for (int y = begin; y < end; ++y) {
            const int top = std::max(0, y - 1);
            const int bottom = std::min(height - 1, y + 1);
            for (int x = 0; x < width; ++x) {
                const int left = std::max(0, x - 1);
                const int right = std::min(width - 1, x + 1);
                const float dx = static_cast<float>(
                        height_map[static_cast<std::size_t>(top) * width + left]
                        + 2.0 * height_map[static_cast<std::size_t>(y) * width + left]
                        + height_map[static_cast<std::size_t>(bottom) * width + left]
                        - height_map[static_cast<std::size_t>(top) * width + right]
                        - 2.0 * height_map[static_cast<std::size_t>(y) * width + right]
                        - height_map[static_cast<std::size_t>(bottom) * width + right]);
                const float dy = static_cast<float>(
                        height_map[static_cast<std::size_t>(top) * width + left]
                        + 2.0 * height_map[static_cast<std::size_t>(top) * width + x]
                        + height_map[static_cast<std::size_t>(top) * width + right]
                        - height_map[static_cast<std::size_t>(bottom) * width + left]
                        - 2.0 * height_map[static_cast<std::size_t>(bottom) * width + x]
                        - height_map[static_cast<std::size_t>(bottom) * width + right]);
                const float inverse_length = 1.0f / std::sqrt(dx * dx + dy * dy + dz * dz);
                const std::size_t output_index =
                        (static_cast<std::size_t>(y) * width + x) * 4;
                output[output_index] = encode_component(dx * inverse_length);
                output[output_index + 1] = encode_component(dy * inverse_length);
                output[output_index + 2] = encode_component(dz * inverse_length);
            }
        }
    };
    parallel_rows(height, pixel_count, max_workers, normal_rows);
}

struct bc4_candidate
{
    std::array<uint8_t, 8> encoded{};
    std::array<uint8_t, 16> decoded{};
    double error = 0.0;
};

uint8_t bc4_value(int endpoint0, int endpoint1, int selector)
{
    if (selector == 0)
        return static_cast<uint8_t>(endpoint0);
    if (selector == 1)
        return static_cast<uint8_t>(endpoint1);
    return static_cast<uint8_t>(((8 - selector) * endpoint0
            + (selector - 1) * endpoint1) / 7);
}

uint8_t decode_bc4_pixel(const uint8_t* block, int pixel)
{
    const int endpoint0 = block[0];
    const int endpoint1 = block[1];
    uint64_t selectors = 0;
    for (int byte = 0; byte < 6; ++byte)
        selectors |= static_cast<uint64_t>(block[2 + byte]) << (byte * 8);
    const int selector = static_cast<int>((selectors >> (pixel * 3)) & 7);
    if (selector == 0)
        return static_cast<uint8_t>(endpoint0);
    if (selector == 1)
        return static_cast<uint8_t>(endpoint1);
    if (endpoint0 > endpoint1)
        return bc4_value(endpoint0, endpoint1, selector);
    if (selector < 6)
        return static_cast<uint8_t>(((6 - selector) * endpoint0
                + (selector - 1) * endpoint1) / 5);
    return selector == 6 ? 0 : 255;
}

double normal_direction_error(uint8_t source_red, uint8_t source_green,
        uint8_t decoded_red, uint8_t decoded_green)
{
    const double sx = source_red / 127.5 - 1.0;
    const double sy = source_green / 127.5 - 1.0;
    const double sz = std::sqrt(std::max(0.0, 1.0 - sx * sx - sy * sy));
    const double dx = decoded_red / 127.5 - 1.0;
    const double dy = decoded_green / 127.5 - 1.0;
    const double dz = std::sqrt(std::max(0.0, 1.0 - dx * dx - dy * dy));
    const double source_length = std::sqrt(sx * sx + sy * sy + sz * sz);
    const double decoded_length = std::sqrt(dx * dx + dy * dy + dz * dz);
    const double dot = std::clamp((sx * dx + sy * dy + sz * dz)
            / (source_length * decoded_length), -1.0, 1.0);
    return 1.0 - dot;
}

bc4_candidate make_bc4_candidate(const std::array<uint8_t, 16>& values,
        const std::array<float, 16>& weights, int endpoint0, int endpoint1)
{
    bc4_candidate result;
    result.encoded[0] = static_cast<uint8_t>(endpoint0);
    result.encoded[1] = static_cast<uint8_t>(endpoint1);
    std::array<uint8_t, 8> palette{};
    for (int selector = 0; selector < 8; ++selector)
        palette[selector] = bc4_value(endpoint0, endpoint1, selector);
    uint64_t selectors = 0;
    for (int pixel = 0; pixel < 16; ++pixel) {
        int best_selector = 0;
        int best_error = std::numeric_limits<int>::max();
        for (int selector = 0; selector < 8; ++selector) {
            const int difference = palette[selector] - values[pixel];
            const int error = difference * difference;
            if (error < best_error) {
                best_error = error;
                best_selector = selector;
            }
        }
        result.decoded[pixel] = palette[best_selector];
        result.error += best_error * weights[pixel];
        selectors |= static_cast<uint64_t>(best_selector) << (pixel * 3);
    }
    for (int byte = 0; byte < 6; ++byte)
        result.encoded[2 + byte] = static_cast<uint8_t>(selectors >> (byte * 8));
    return result;
}

std::array<bc4_candidate, 2> channel_candidates(
        const std::array<uint8_t, 16>& values, const std::array<float, 16>& weights)
{
    int minimum = 255;
    int maximum = 0;
    for (int pixel = 0; pixel < 16; ++pixel) {
        if (weights[pixel] > 0.0f) {
            minimum = std::min(minimum, static_cast<int>(values[pixel]));
            maximum = std::max(maximum, static_cast<int>(values[pixel]));
        }
    }
    if (minimum > maximum) {
        minimum = *std::min_element(values.begin(), values.end());
        maximum = *std::max_element(values.begin(), values.end());
    }

    std::array<bc4_candidate, 2> candidates{};
    std::size_t candidate_count = 0;
    constexpr std::array<int, 3> offsets{-4, 0, 4};
    for (int maximum_offset : offsets) {
        for (int minimum_offset : offsets) {
            const int endpoint0 = std::clamp(maximum + maximum_offset, 1, 255);
            const int endpoint1 = std::clamp(minimum + minimum_offset, 0, 254);
            if (endpoint0 <= endpoint1)
                continue;
            bc4_candidate candidate = make_bc4_candidate(
                    values, weights, endpoint0, endpoint1);
            std::size_t insert_at = 0;
            while (insert_at < candidate_count
                    && candidates[insert_at].error <= candidate.error) {
                ++insert_at;
            }
            if (insert_at >= candidates.size())
                continue;
            if (candidate_count < candidates.size())
                ++candidate_count;
            for (std::size_t index = candidate_count - 1; index > insert_at; --index)
                candidates[index] = candidates[index - 1];
            candidates[insert_at] = candidate;
        }
    }
    if (candidate_count == 1)
        candidates[1] = candidates[0];
    return candidates;
}

void optimize_normal_block(const std::vector<uint8_t>& rgba, int width, int height,
        int block_x, int block_y, uint8_t* output)
{
    std::array<uint8_t, 16> red{};
    std::array<uint8_t, 16> green{};
    std::array<float, 16> weights{};
    for (int y = 0; y < 4; ++y) {
        const int source_y = std::min(block_y * 4 + y, height - 1);
        for (int x = 0; x < 4; ++x) {
            const int source_x = std::min(block_x * 4 + x, width - 1);
            const int pixel = y * 4 + x;
            const std::size_t source =
                    (static_cast<std::size_t>(source_y) * width + source_x) * 4;
            red[pixel] = rgba[source];
            green[pixel] = rgba[source + 1];
            weights[pixel] = rgba[source + 3] / 255.0f;
        }
    }

    double baseline_error = 0.0;
    for (int pixel = 0; pixel < 16; ++pixel) {
        baseline_error += normal_direction_error(red[pixel], green[pixel],
                decode_bc4_pixel(output, pixel), decode_bc4_pixel(output + 8, pixel))
                * weights[pixel];
    }
    constexpr double OPTIMIZATION_ERROR_THRESHOLD = 0.001;
    if (baseline_error <= OPTIMIZATION_ERROR_THRESHOLD)
        return;

    const auto red_candidates = channel_candidates(red, weights);
    const auto green_candidates = channel_candidates(green, weights);
    const bc4_candidate* best_red = &red_candidates[0];
    const bc4_candidate* best_green = &green_candidates[0];
    double best_error = std::numeric_limits<double>::infinity();
    for (const bc4_candidate& red_candidate : red_candidates) {
        for (const bc4_candidate& green_candidate : green_candidates) {
            double error = 0.0;
            for (int pixel = 0; pixel < 16; ++pixel) {
                if (weights[pixel] <= 0.0f)
                    continue;
                error += normal_direction_error(red[pixel], green[pixel],
                        red_candidate.decoded[pixel], green_candidate.decoded[pixel])
                        * weights[pixel];
            }
            if (error < best_error) {
                best_error = error;
                best_red = &red_candidate;
                best_green = &green_candidate;
            }
        }
    }
    if (best_error < baseline_error) {
        std::copy(best_red->encoded.begin(), best_red->encoded.end(), output);
        std::copy(best_green->encoded.begin(), best_green->encoded.end(), output + 8);
    }
}

void make_next_mip(const std::vector<uint8_t>& source, int source_width, int source_height,
        std::vector<uint8_t>& destination, int destination_width, int destination_height,
        unsigned int max_workers = configured_workers())
{
    destination.resize(static_cast<std::size_t>(destination_width)
            * static_cast<std::size_t>(destination_height) * 4);
    const auto generate_rows = [&](int begin, int end) {
        for (int y = begin; y < end; ++y) {
            for (int x = 0; x < destination_width; ++x) {
                float nx = 0.0f;
                float ny = 0.0f;
                float nz = 0.0f;
                float weight = 0.0f;
                unsigned int alpha_sum = 0;
                unsigned int sample_count = 0;
                const float scale_x = static_cast<float>(source_width) / destination_width;
                const float scale_y = static_cast<float>(source_height) / destination_height;
                const float center_x = (x + 0.5f) * scale_x - 0.5f;
                const float center_y = (y + 0.5f) * scale_y - 0.5f;
                const int source_x_begin = static_cast<int>(std::floor(center_x - scale_x));
                const int source_x_end = static_cast<int>(std::ceil(center_x + scale_x));
                const int source_y_begin = static_cast<int>(std::floor(center_y - scale_y));
                const int source_y_end = static_cast<int>(std::ceil(center_y + scale_y));
                for (int sy = source_y_begin; sy < source_y_end; ++sy) {
                    for (int sx = source_x_begin; sx < source_x_end; ++sx) {
                        const int clamped_x = std::clamp(sx, 0, source_width - 1);
                        const int clamped_y = std::clamp(sy, 0, source_height - 1);
                        const float filter_weight = std::max(0.0f,
                                1.0f - std::abs((sx - center_x) / scale_x))
                                * std::max(0.0f,
                                        1.0f - std::abs((sy - center_y) / scale_y));
                        const std::size_t index =
                                (static_cast<std::size_t>(clamped_y) * source_width
                                + clamped_x) * 4;
                        const float alpha = source[index + 3] / 255.0f;
                        const float normal_weight = alpha * filter_weight;
                        nx += (source[index] / 127.5f - 1.0f) * normal_weight;
                        ny += (source[index + 1] / 127.5f - 1.0f) * normal_weight;
                        nz += (source[index + 2] / 127.5f - 1.0f) * normal_weight;
                        weight += normal_weight;
                        alpha_sum += static_cast<unsigned int>(
                                std::lround(source[index + 3] * filter_weight));
                        sample_count += static_cast<unsigned int>(
                                std::lround(255.0f * filter_weight));
                    }
                }

                if (weight > 0.0f) {
                    nx /= weight;
                    ny /= weight;
                    nz /= weight;
                    const float length = std::sqrt(nx * nx + ny * ny + nz * nz);
                    if (length > 1.0e-12f) {
                        nx /= length;
                        ny /= length;
                        nz /= length;
                    } else {
                        nx = ny = 0.0f;
                        nz = 1.0f;
                    }
                } else {
                    nx = ny = 0.0f;
                    nz = 1.0f;
                }

                const std::size_t output =
                        (static_cast<std::size_t>(y) * destination_width + x) * 4;
                destination[output] = encode_component(nx);
                destination[output + 1] = encode_component(ny);
                destination[output + 2] = encode_component(nz);
                destination[output + 3] = static_cast<uint8_t>(
                        sample_count == 0 ? 0
                        : (alpha_sum * 255U + sample_count / 2) / sample_count);
            }
        }
    };
    parallel_rows(destination_height,
            static_cast<std::size_t>(destination_width) * destination_height,
            max_workers, generate_rows);
}

void compress_level(const std::vector<uint8_t>& rgba, int width, int height, uint8_t* output,
        unsigned int max_workers = configured_workers(), bool optimize_endpoints = true)
{
    const int padded_width = (width + 3) & ~3;
    const int padded_height = (height + 3) & ~3;
    std::vector<uint8_t> padded(static_cast<std::size_t>(padded_width)
            * static_cast<std::size_t>(padded_height) * 2);
    const auto pad_rows = [&](int begin, int end) {
        for (int y = begin; y < end; ++y) {
            const int source_y = std::min(y, height - 1);
            for (int x = 0; x < padded_width; ++x) {
                const int source_x = std::min(x, width - 1);
                const std::size_t source_index =
                        (static_cast<std::size_t>(source_y) * width + source_x) * 4;
                const std::size_t destination_index =
                        (static_cast<std::size_t>(y) * padded_width + x) * 2;
                padded[destination_index] = rgba[source_index];
                padded[destination_index + 1] = rgba[source_index + 1];
            }
        }
    };
    const std::size_t padded_pixels =
            static_cast<std::size_t>(padded_width) * padded_height;
    parallel_rows(padded_height, padded_pixels, max_workers, pad_rows);

    const int block_rows = padded_height / 4;
    const auto compress_rows = [&](int begin, int end) {
        rgba_surface surface{
                padded.data() + static_cast<std::size_t>(begin) * 4 * padded_width * 2,
                padded_width, (end - begin) * 4, padded_width * 2};
        CompressBlocksBC5(&surface,
                output + static_cast<std::size_t>(begin) * padded_width * 4);
        if (optimize_endpoints) {
            const int blocks_wide = padded_width / 4;
            for (int block_y = begin; block_y < end; ++block_y) {
                for (int block_x = 0; block_x < blocks_wide; ++block_x) {
                    optimize_normal_block(rgba, width, height, block_x, block_y,
                            output + (static_cast<std::size_t>(block_y) * blocks_wide
                            + block_x) * 16);
                }
            }
        }
    };
    parallel_rows(block_rows, padded_pixels, max_workers, compress_rows);
}

jint encode(JNIEnv* env, jobject source_buffer, jint width, jint height, jint stride,
        jint mip_policy, jobject destination_buffer)
{
    if (source_buffer == nullptr || destination_buffer == nullptr)
        return NULL_BUFFER;
    auto* source = static_cast<const uint8_t*>(env->GetDirectBufferAddress(source_buffer));
    auto* destination = static_cast<uint8_t*>(env->GetDirectBufferAddress(destination_buffer));
    const jlong source_capacity = env->GetDirectBufferCapacity(source_buffer);
    const jlong destination_capacity = env->GetDirectBufferCapacity(destination_buffer);
    if (source == nullptr || destination == nullptr
            || source_capacity < 0 || destination_capacity < 0)
        return NOT_DIRECT;
    if (width < 1 || height < 1 || width > MAX_DIMENSION || height > MAX_DIMENSION)
        return INVALID_DIMENSIONS;
    if (mip_policy != MIP_BASE_ONLY && mip_policy != MIP_FULL_CHAIN)
        return UNSUPPORTED_MIP_POLICY;

    std::size_t minimum_stride;
    if (!checked_multiply(static_cast<std::size_t>(width), 4, minimum_stride))
        return ARITHMETIC_OVERFLOW;
    if (stride < 0 || static_cast<std::size_t>(stride) < minimum_stride)
        return INVALID_STRIDE;

    std::size_t row_offset;
    std::size_t required_source;
    if (!checked_multiply(static_cast<std::size_t>(height - 1),
            static_cast<std::size_t>(stride), row_offset)
            || !checked_add(row_offset, minimum_stride, required_source))
        return ARITHMETIC_OVERFLOW;
    if (required_source > static_cast<std::size_t>(source_capacity))
        return SOURCE_TOO_SMALL;

    std::size_t required_destination;
    if (!required_output_bytes(width, height, mip_policy, required_destination))
        return ARITHMETIC_OVERFLOW;
    if (required_destination > static_cast<std::size_t>(destination_capacity))
        return DESTINATION_TOO_SMALL;

    std::size_t pixel_count;
    std::size_t rgba_bytes;
    if (!checked_multiply(static_cast<std::size_t>(width),
            static_cast<std::size_t>(height), pixel_count)
            || !checked_multiply(pixel_count, 4, rgba_bytes))
        return ARITHMETIC_OVERFLOW;

    std::vector<uint8_t> current(rgba_bytes);
    for (int y = 0; y < height; ++y) {
        std::copy_n(source + static_cast<std::size_t>(y) * stride,
                minimum_stride, current.data() + static_cast<std::size_t>(y) * minimum_stride);
    }

    std::size_t destination_offset = 0;
    int current_width = width;
    int current_height = height;
    for (;;) {
        std::size_t compressed_bytes;
        if (!level_bytes(current_width, current_height, compressed_bytes))
            return ARITHMETIC_OVERFLOW;
        const bool optimize_endpoints =
                std::max(current_width, current_height) >= OPTIMIZED_MIP_MIN_DIMENSION;
        compress_level(current, current_width, current_height,
                destination + destination_offset, configured_workers(), optimize_endpoints);
        destination_offset += compressed_bytes;
        if (mip_policy == MIP_BASE_ONLY || (current_width == 1 && current_height == 1))
            return OK;

        const int next_width = std::max(1, current_width / 2);
        const int next_height = std::max(1, current_height / 2);
        std::vector<uint8_t> next;
        make_next_mip(current, current_width, current_height, next, next_width, next_height);
        current.swap(next);
        current_width = next_width;
        current_height = next_height;
    }
}

jint generate_normals(JNIEnv* env, jintArray source_array, jint width, jint height,
        jobject destination_buffer)
{
    if (source_array == nullptr || destination_buffer == nullptr)
        return NULL_BUFFER;
    auto* destination =
            static_cast<uint8_t*>(env->GetDirectBufferAddress(destination_buffer));
    const jlong destination_capacity = env->GetDirectBufferCapacity(destination_buffer);
    if (destination == nullptr || destination_capacity < 0)
        return NOT_DIRECT;
    if (width < 1 || height < 1 || width > MAX_DIMENSION || height > MAX_DIMENSION)
        return INVALID_DIMENSIONS;

    std::size_t pixel_count;
    std::size_t rgba_bytes;
    if (!checked_multiply(static_cast<std::size_t>(width),
            static_cast<std::size_t>(height), pixel_count)
            || !checked_multiply(pixel_count, 4, rgba_bytes))
        return ARITHMETIC_OVERFLOW;
    if (pixel_count > static_cast<std::size_t>(env->GetArrayLength(source_array)))
        return SOURCE_TOO_SMALL;
    if (rgba_bytes > static_cast<std::size_t>(destination_capacity))
        return DESTINATION_TOO_SMALL;

    static_assert(sizeof(jint) == sizeof(int32_t));
    std::vector<jint> source(pixel_count);
    env->GetIntArrayRegion(source_array, 0, static_cast<jsize>(pixel_count), source.data());
    if (env->ExceptionCheck())
        return INTERNAL_ERROR;
    generate_normal_map(reinterpret_cast<const int32_t*>(source.data()),
            width, height, destination);
    return OK;
}

} // namespace

extern "C" JNIEXPORT jint JNICALL
Java_org_dark_shaders_util_BC5Encoder_encodeNative(JNIEnv* env, jclass, jobject source,
        jint width, jint height, jint stride, jint mip_policy, jobject destination) noexcept
{
    try {
        return encode(env, source, width, height, stride, mip_policy, destination);
    } catch (const std::bad_alloc&) {
        return OUT_OF_MEMORY;
    } catch (...) {
        return INTERNAL_ERROR;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_org_dark_shaders_util_BC5Encoder_generateNormalMapNative(JNIEnv* env, jclass,
        jintArray source, jint width, jint height, jobject destination) noexcept
{
    try {
        return generate_normals(env, source, width, height, destination);
    } catch (const std::bad_alloc&) {
        return OUT_OF_MEMORY;
    } catch (...) {
        return INTERNAL_ERROR;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_org_dark_shaders_util_BC5Encoder_selfTestNative(JNIEnv*, jclass) noexcept
{
    try {
        std::vector<uint8_t> rgba(4 * 4 * 4, 0);
        for (std::size_t i = 0; i < rgba.size(); i += 4) {
            rgba[i] = 128;
            rgba[i + 1] = 128;
            rgba[i + 2] = 255;
            rgba[i + 3] = 255;
        }
        uint8_t output[16]{};
        compress_level(rgba, 4, 4, output);
        return std::any_of(std::begin(output), std::end(output),
                [](uint8_t value) { return value != 0; }) ? OK : INTERNAL_ERROR;
    } catch (const std::bad_alloc&) {
        return OUT_OF_MEMORY;
    } catch (...) {
        return INTERNAL_ERROR;
    }
}
