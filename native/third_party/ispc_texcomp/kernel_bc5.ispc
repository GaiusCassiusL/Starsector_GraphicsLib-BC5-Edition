////////////////////////////////////////////////////////////////////////////////
// Copyright (c) 2016, Intel Corporation
//
// Permission is hereby granted, free of charge, to any person obtaining a copy
// of this software and associated documentation files (the "Software"), to
// deal in the Software without restriction, including without limitation the
// rights to use, copy, modify, merge, publish, distribute, sublicense, and/or
// sell copies of the Software, and to permit persons to whom the Software is
// furnished to do so, subject to the following conditions:
//
// The above copyright notice and this permission notice shall be included in
// all copies or substantial portions of the Software.
//
// THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
// IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
// FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
// AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
// LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING
// FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS
// IN THE SOFTWARE.
////////////////////////////////////////////////////////////////////////////////
// Minimal BC5-only extraction of upstream ispc_texcomp/kernel.ispc.

#ifndef ISPC_UINT_IS_DEFINED
typedef unsigned int8 uint8;
typedef unsigned int32 uint32;
#endif

struct rgba_surface
{
    uint8* ptr;
    int width, height, stride;
};

inline unsigned int32 gather_uint(const uniform unsigned int32* const uniform ptr, int idx)
{
    return ptr[idx];
}

inline void scatter_uint(uniform unsigned int32* ptr, int idx, uint32 value)
{
    ptr[idx] = value;
}

inline void load_block_interleaved_rg_8bit(float block[32], uniform rgba_surface* uniform src, int xx, uniform int yy)
{
    for (uniform int y = 0; y < 4; y++)
    {
        uniform unsigned int32* uniform src_ptr =
                (unsigned int32*)&src->ptr[(yy * 4 + y) * src->stride];
        unsigned int32 rgrg0 = gather_uint(src_ptr, xx * 2);
        unsigned int32 rgrg1 = gather_uint(src_ptr, xx * 2 + 1);

        block[16 * 0 + y * 4 + 0] = (int)((rgrg0 >> 0) & 255);
        block[16 * 0 + y * 4 + 1] = (int)((rgrg0 >> 16) & 255);
        block[16 * 0 + y * 4 + 2] = (int)((rgrg1 >> 0) & 255);
        block[16 * 0 + y * 4 + 3] = (int)((rgrg1 >> 16) & 255);
        block[16 * 1 + y * 4 + 0] = (int)((rgrg0 >> 8) & 255);
        block[16 * 1 + y * 4 + 1] = (int)((rgrg0 >> 24) & 255);
        block[16 * 1 + y * 4 + 2] = (int)((rgrg1 >> 8) & 255);
        block[16 * 1 + y * 4 + 3] = (int)((rgrg1 >> 24) & 255);
    }
}

inline void store_data(uniform uint8 dst[], int width, int xx, uniform int yy,
        uint32 data[], int data_size)
{
    for (uniform int k = 0; k < data_size; k++)
    {
        uniform uint32* dst_ptr = (uint32*)&dst[yy * width * data_size];
        scatter_uint(dst_ptr, xx * data_size + k, data[k]);
    }
}

inline void CompressBlockBC3_alpha(float block[16], uint32 data[2])
{
    float ep[2] = { 255, 0 };
    for (uniform int k = 0; k < 16; k++)
    {
        ep[0] = min(ep[0], block[k]);
        ep[1] = max(ep[1], block[k]);
    }
    if (ep[0] == ep[1])
        ep[1] = ep[0] + 0.1f;

    uint32 qblock[2] = { 0, 0 };
    float scale = 7.0f / (ep[1] - ep[0]);
    for (uniform int k = 0; k < 16; k++)
    {
        int q = clamp((int)((block[k] - ep[0]) * scale + 0.5f), 0, 7);
        q = 7 - q;
        if (q > 0)
            q++;
        if (q == 8)
            q = 1;
        qblock[k / 8] |= q << ((k % 8) * 3);
    }

    data[0] = clamp((int)ep[0], 0, 255) * 256 + clamp((int)ep[1], 0, 255);
    data[0] |= qblock[0] << 16;
    data[1] = qblock[0] >> 16;
    data[1] |= qblock[1] << 8;
}

inline void CompressBlockBC5(uniform rgba_surface src[], int xx, uniform int yy,
        uniform uint8 dst[])
{
    float block[32];
    uint32 data[4];
    load_block_interleaved_rg_8bit(block, src, xx, yy);
    CompressBlockBC3_alpha(block, data);
    CompressBlockBC3_alpha(&block[16], &data[2]);
    store_data(dst, src->width, xx, yy, data, 4);
}

export void CompressBlocksBC5_ispc(uniform rgba_surface src[], uniform uint8 dst[])
{
    for (uniform int yy = 0; yy < src->height / 4; yy++)
    foreach (xx = 0 ... src->width / 4)
        CompressBlockBC5(src, xx, yy, dst);
}
