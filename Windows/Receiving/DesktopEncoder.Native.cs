using System.Runtime.InteropServices;

namespace InputLink;

// Synchronous, inbox Media Foundation H.264 MFT (wmcodecdsp.h).
// The uncalled COM methods below only reserve their SDK vtable positions.
internal sealed partial class DesktopEncoder
{
    [DllImport("mfplat.dll")] private static extern int MFStartup(int version, int flags);
    [DllImport("mfplat.dll")] private static extern int MFShutdown();
    [DllImport("mfplat.dll", PreserveSig = false)] private static extern void MFCreateMediaType(out IMediaType type);
    [DllImport("mfplat.dll", PreserveSig = false)] private static extern void MFCreateSample(out ISample sample);
    [DllImport("mfplat.dll", PreserveSig = false)] private static extern void MFCreateMemoryBuffer(int bytes, out IBuffer buffer);

    [StructLayout(LayoutKind.Sequential)]
    private struct StreamInfo { public int Flags, Size, Alignment; }

    [StructLayout(LayoutKind.Sequential)]
    private struct Output
    {
        public int Stream;
        public nint Sample;
        public int Status;
        public nint Events;
    }

    // VARIANT, x64. The encoder takes VT_BOOL for low latency and VT_UI4 for rates.
    [StructLayout(LayoutKind.Explicit, Size = 24)]
    private struct Variant
    {
        [FieldOffset(0)] public ushort Type;
        [FieldOffset(8)] public int Value;
    }

    [ComImport, Guid("6ca50344-051a-4ded-9779-a43305165e35")]
    private class H264Encoder { }

    [ComImport, Guid("901db4c7-31ce-41a2-85dc-8fa0bf41b8da"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface ICodecApi
    {
        void IsSupported(); void IsModifiable(); void GetParameterRange(); void GetParameterValues();
        void GetDefaultValue(); void GetValue();
        [PreserveSig] int SetValue(in Guid key, in Variant value);
    }

    [ComImport, Guid("bf94c121-5b05-4e6f-8000-ba598961414d"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface ITransform
    {
        void GetStreamLimits(); void GetStreamCount(); void GetStreamIDs(); void GetInputStreamInfo();
        void GetOutputStreamInfo(int stream, out StreamInfo info);
        void GetAttributes(); void GetInputStreamAttributes(); void GetOutputStreamAttributes();
        void DeleteInputStream(); void AddInputStreams(); void GetInputAvailableType(); void GetOutputAvailableType();
        void SetInputType(int stream, IMediaType type, int flags);
        void SetOutputType(int stream, IMediaType type, int flags);
        void GetInputCurrentType(); void GetOutputCurrentType(int stream, out IMediaType type);
        void GetInputStatus(); void GetOutputStatus(); void SetOutputBounds(); void ProcessEvent();
        [PreserveSig] int ProcessMessage(int message, nint parameter);
        void ProcessInput(int stream, ISample sample, int flags);
        [PreserveSig] int ProcessOutput(int flags, int count, ref Output data, out int status);
    }

    [ComImport, Guid("44ae0fa8-ea31-4109-8d2e-4cae4997c555"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IMediaType
    {
        void GetItem(); void GetItemType(); void CompareItem(); void Compare();
        void GetUInt32(); void GetUInt64(); void GetDouble(); void GetGuid();
        void GetStringLength(); void GetString(); void GetAllocatedString(); void GetBlobSize();
        void GetBlob(); void GetAllocatedBlob(in Guid key, out nint data, out int size);
        void GetUnknown(); void SetItem(); void DeleteItem(); void DeleteAllItems();
        void SetUInt32(in Guid key, int value);
        void SetUInt64(in Guid key, long value);
        void SetDouble(); void SetGuid(in Guid key, in Guid value);
    }

    [ComImport, Guid("c40a00f2-b93a-4d80-ae8c-5a1c634f58e4"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface ISample
    {
        // IMFSample inherits all 30 IMFAttributes methods.
        void GetItem(); void GetItemType(); void CompareItem(); void Compare();
        void GetUInt32(); void GetUInt64(); void GetDouble(); void GetGuid();
        void GetStringLength(); void GetString(); void GetAllocatedString(); void GetBlobSize();
        void GetBlob(); void GetAllocatedBlob(); void GetUnknown(); void SetItem();
        void DeleteItem(); void DeleteAllItems(); void SetUInt32(); void SetUInt64();
        void SetDouble(); void SetGuid(); void SetString(); void SetBlob(); void SetUnknown();
        void LockStore(); void UnlockStore(); void GetCount(); void GetItemByIndex(); void CopyAllItems();
        void GetSampleFlags(); void SetSampleFlags(); void GetSampleTime();
        void SetSampleTime(long time);
        void GetSampleDuration();
        void SetSampleDuration(long duration);
        void GetBufferCount(); void GetBufferByIndex(); void ConvertToContiguousBuffer();
        void AddBuffer(IBuffer buffer);
    }

    [ComImport, Guid("045fa593-8799-42b8-bc8d-8968c6453507"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IBuffer
    {
        void Lock(out nint data, out int capacity, out int length);
        void Unlock();
        void GetCurrentLength();
        void SetCurrentLength(int length);
    }
}
