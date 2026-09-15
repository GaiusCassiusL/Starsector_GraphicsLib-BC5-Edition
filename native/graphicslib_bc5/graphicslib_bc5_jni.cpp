#include <jni.h>

#include <algorithm>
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
                const int source_y_begin = y * source_height / destination_height;
                const int source_y_end = (y + 1) * source_height / destination_height;
                const int source_x_begin = x * source_width / destination_width;
                const int source_x_end = (x + 1) * source_width / destination_width;
                for (int sy = source_y_begin; sy < source_y_end; ++sy) {
                    for (int sx = source_x_begin; sx < source_x_end; ++sx) {
                        const std::size_t index =
                                (static_cast<std::size_t>(sy) * source_width + sx) * 4;
                        const float alpha = source[index + 3] / 255.0f;
                        nx += (source[index] / 127.5f - 1.0f) * alpha;
                        ny += (source[index + 1] / 127.5f - 1.0f) * alpha;
                        nz += (source[index + 2] / 127.5f - 1.0f) * alpha;
                        weight += alpha;
                        alpha_sum += source[index + 3];
                        ++sample_count;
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
                        (alpha_sum + sample_count / 2) / sample_count);
            }
        }
    };
    parallel_rows(destination_height,
            static_cast<std::size_t>(destination_width) * destination_height,
            max_workers, generate_rows);
}

void compress_level(const std::vector<uint8_t>& rgba, int width, int height, uint8_t* output,
        unsigned int max_workers = configured_workers())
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
        compress_level(current, current_width, current_height, destination + destination_offset);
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
