using System.Runtime.InteropServices;

namespace InputLink;

// One instance per continuous stream, called and disposed on the same worker.
// No capture or transport here. Times are in Media Foundation's 100 ns units.
internal sealed partial class DesktopEncoder : IDisposable
{
    private readonly int width, height, outputBytes;
    private readonly byte[] nv12;
    private ITransform? transform;
    private long frame;
    private bool first = true, disposed;

    internal DesktopEncoder(int width, int height, int bitrate)
    {
        if (width is < 2 or > 4096 || width % 2 != 0) throw new ArgumentOutOfRangeException(nameof(width));
        if (height is < 2 or > 4096 || height % 2 != 0) throw new ArgumentOutOfRangeException(nameof(height));
        if (bitrate <= 0) throw new ArgumentOutOfRangeException(nameof(bitrate));
        this.width = width;
        this.height = height;
        nv12 = new byte[width * height * 3 / 2];
        Marshal.ThrowExceptionForHR(MFStartup(0x20070, 1)); // MF_VERSION, MFSTARTUP_NOSOCKET
        try
        {
            transform = (ITransform)new H264Encoder();
            var codec = (ICodecApi)transform;
            Marshal.ThrowExceptionForHR(codec.SetValue(new Guid("9c27891a-ed7a-40e1-88e8-b22727a024ee"),
                new Variant { Type = 11, Value = -1 })); // AVLowLatencyMode
            void Option(string key, int value) => Marshal.ThrowExceptionForHR(
                codec.SetValue(new Guid(key), new Variant { Type = 19, Value = value }));
            Option("1c0608e9-370c-4710-8a58-cb6181c42423", 0); // AVEncCommonRateControlMode: CBR
            Option("98332df8-03cd-476b-89fa-3f9e442dec9f", 25); // AVEncCommonQualityVsSpeed
            Option("8d390aac-dc5c-4200-b57f-814d04babab2", 0); // AVEncMPVDefaultBPictureCount
            Option("95f31b26-95a4-41aa-9303-246a7fc6eef1", 30); // AVEncMPVGOPSize

            // The Microsoft encoder requires the output type before the input.
            Configure(transform, bitrate);
            Configure(transform, 0);
            transform.GetOutputStreamInfo(0, out var info);
            if ((info.Flags & 0x100) != 0 || info.Size is <= 0 or > 32 * 1024 * 1024)
                throw new NotSupportedException("Unsupported H.264 sample allocation.");
            outputBytes = info.Size;
            Marshal.ThrowExceptionForHR(transform.ProcessMessage(0x10000000, 0)); // BEGIN_STREAMING
            Marshal.ThrowExceptionForHR(transform.ProcessMessage(0x10000003, 0)); // START_OF_STREAM
        }
        catch { Dispose(); throw; }
    }

    private void Configure(ITransform encoder, int bitrate)
    {
        MFCreateMediaType(out var type);
        try
        {
            type.SetGuid(new Guid("48eba18e-f8c9-4687-bf11-0a74c9f96a8f"),
                new Guid("73646976-0000-0010-8000-00aa00389b71")); // MFMediaType_Video
            type.SetGuid(new Guid("f7e34c9a-42e8-4714-b74b-cb29d72c35e5"), bitrate != 0
                ? new Guid("34363248-0000-0010-8000-00aa00389b71")  // H264, one complete picture per sample
                : new Guid("3231564e-0000-0010-8000-00aa00389b71")); // NV12
            type.SetUInt64(new Guid("1652c33d-d6b2-4012-b834-72030849a37d"), ((long)width << 32) | (uint)height);
            type.SetUInt64(new Guid("c459a2e8-3d2c-4e44-b132-fee5156c7bb0"), (30L << 32) | 1); // 30 fps
            type.SetUInt64(new Guid("c6376a1e-8d0a-4027-be45-6d9a0ad39bb6"), (1L << 32) | 1); // square pixels
            type.SetUInt32(new Guid("e2724bb8-e676-4806-b4b2-a8d6efb44ccd"), 2); // progressive
            if (bitrate != 0)
            {
                type.SetUInt32(new Guid("20332624-fb0d-4d9e-bd0d-cbf6786c102e"), bitrate);
                type.SetUInt32(new Guid("ad76a80b-2d5c-4e0b-b375-64e520137036"), 66); // Baseline
                encoder.SetOutputType(0, type, 0);
            }
            else
            {
                type.SetUInt32(new Guid("644b4e48-1e02-4516-b0eb-c01ca9d49ac6"), width); // stride
                encoder.SetInputType(0, type, 0);
            }
        }
        finally { Marshal.ReleaseComObject(type); }
    }

    internal byte[]? Encode(byte[] bgra)
    {
        ObjectDisposedException.ThrowIf(disposed, this);
        if (bgra.Length != width * height * 4) throw new ArgumentException("Invalid BGRA size.", nameof(bgra));
        ConvertPixels(bgra, width, height, nv12);
        using (var input = new Sample(nv12.Length))
        {
            input.Buffer.Lock(out nint target, out _, out _);
            try { Marshal.Copy(nv12, 0, target, nv12.Length); }
            finally { input.Buffer.Unlock(); }
            input.Buffer.SetCurrentLength(nv12.Length);
            long time = frame * TimeSpan.TicksPerSecond / 30;
            input.Value.SetSampleTime(time);
            input.Value.SetSampleDuration((frame + 1) * TimeSpan.TicksPerSecond / 30 - time);
            transform!.ProcessInput(0, input.Value, 0);
            ++frame;
        }
        using var output = new Sample(outputBytes);
        var pointer = Marshal.GetComInterfaceForObject(output.Value, typeof(ISample));
        var data = new Output { Sample = pointer };
        try
        {
            int result = transform.ProcessOutput(0, 1, ref data, out _);
            if (result == unchecked((int)0xc00d6d72)) return null; // MF_E_TRANSFORM_NEED_MORE_INPUT
            Marshal.ThrowExceptionForHR(result);
            if (data.Status != 0 || data.Sample != pointer) throw new InvalidOperationException("Incomplete H.264 sample.");
        }
        finally
        {
            if (data.Events != 0) Marshal.Release(data.Events);
            Marshal.Release(pointer);
        }
        output.Buffer.Lock(out nint source, out int capacity, out int length);
        byte[] unit;
        try
        {
            if (length < 1 || length > capacity) throw new InvalidOperationException("Invalid H.264 sample length.");
            unit = new byte[length];
            Marshal.Copy(source, unit, 0, length);
        }
        finally { output.Buffer.Unlock(); }
        if (!first) return unit;
        first = false;
        return StartUnit(transform, unit);
    }

    // Some versions place the Annex B parameter sets on the negotiated
    // output type. Never start the peer decoder with an undecodable P frame.
    private static byte[] StartUnit(ITransform encoder, byte[] unit)
    {
        if (!ContainsNal(unit, 5)) throw new InvalidOperationException("Expected an H.264 IDR.");
        if (ContainsNal(unit, 7) && ContainsNal(unit, 8)) return unit;
        encoder.GetOutputCurrentType(0, out var type);
        try
        {
            type.GetAllocatedBlob(new Guid("3c036de7-3ad0-4c9e-9216-ee6d6ac21cb3"), out nint data, out int size);
            try
            {
                if (size is < 1 or > 65536) throw new InvalidOperationException("Invalid H.264 headers.");
                var header = new byte[size];
                Marshal.Copy(data, header, 0, size);
                if (!ContainsNal(header, 7) || !ContainsNal(header, 8))
                    throw new InvalidOperationException("Missing H.264 headers.");
                return [.. header, .. unit];
            }
            finally { Marshal.FreeCoTaskMem(data); }
        }
        finally { Marshal.ReleaseComObject(type); }
    }

    private static bool ContainsNal(byte[] data, int kind)
    {
        for (int i = 3; i < data.Length; ++i)
            if (data[i - 1] == 1 && data[i - 2] == 0 && data[i - 3] == 0 && (data[i] & 31) == kind) return true;
        return false;
    }

    // Limited-range BT.601. Y is full resolution, then interleaved U,V
    // from the average of each 2 x 2 group. BGRA rows are top down.
    internal static void ConvertPixels(ReadOnlySpan<byte> bgra, int width, int height, Span<byte> target)
    {
        int uv = width * height;
        for (int y = 0; y < height; y += 2)
        for (int x = 0; x < width; x += 2)
        {
            int r = 0, g = 0, b = 0;
            for (int row = 0; row < 2; ++row)
            {
                int luma = (y + row) * width + x;
                int i = luma * 4;
                int b0 = bgra[i], g0 = bgra[i + 1], r0 = bgra[i + 2];
                int b1 = bgra[i + 4], g1 = bgra[i + 5], r1 = bgra[i + 6];
                target[luma] = (byte)(16 + ((66 * r0 + 129 * g0 + 25 * b0 + 128) >> 8));
                target[luma + 1] = (byte)(16 + ((66 * r1 + 129 * g1 + 25 * b1 + 128) >> 8));
                r += r0 + r1;
                g += g0 + g1;
                b += b0 + b1;
            }
            target[uv++] = (byte)(128 + ((-38 * r - 74 * g + 112 * b + 512) >> 10));
            target[uv++] = (byte)(128 + ((112 * r - 94 * g - 18 * b + 512) >> 10));
        }
    }

    private sealed class Sample : IDisposable
    {
        internal readonly ISample Value;
        internal readonly IBuffer Buffer;
        internal Sample(int bytes)
        {
            MFCreateSample(out Value);
            try
            {
                MFCreateMemoryBuffer(bytes, out Buffer);
                Value.AddBuffer(Buffer);
            }
            catch { Dispose(); throw; }
        }

        public void Dispose()
        {
            if (Buffer != null) Marshal.ReleaseComObject(Buffer);
            Marshal.ReleaseComObject(Value);
        }
    }

    public void Dispose()
    {
        if (disposed) return;
        disposed = true;
        try
        {
            if (transform != null)
            {
                transform.ProcessMessage(0, 0); // FLUSH. Never emit delayed frames after revocation.
                transform.ProcessMessage(0x10000001, 0); // END_STREAMING
                Marshal.ReleaseComObject(transform);
                transform = null;
            }
        }
        finally
        {
            Array.Clear(nv12);
            MFShutdown();
        }
    }
}
