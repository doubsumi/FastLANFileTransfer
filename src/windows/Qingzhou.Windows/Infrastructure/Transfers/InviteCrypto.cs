using System.IO;
using System.Numerics;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;

namespace Qingzhou.Windows.Infrastructure.Transfers;

/// <summary>
/// Stream cipher for files delivered through a receive invitation. Mirrors the Android backend:
/// AES-256-CTR with key/IV derived from the build-time InviteKey prefix, the 64-hex invitation
/// token and the lowercase fileId, so ciphertext length equals plaintext length and downloads
/// stay fully streaming.
/// </summary>
public static class InviteCrypto
{
    public static string NewToken()
    {
        Span<byte> bytes = stackalloc byte[32];
        RandomNumberGenerator.Fill(bytes);
        return Convert.ToHexString(bytes).ToLowerInvariant();
    }

    public static bool IsValidToken(string? token)
    {
        if (token is not { Length: 64 }) return false;
        foreach (var ch in token)
        {
            if (ch is not ((>= '0' and <= '9') or (>= 'a' and <= 'f'))) return false;
        }
        return true;
    }

    public static Stream CreateDecryptingStream(Stream inner, string token, Guid fileId) =>
        new AesCtrStream(inner, Derive(token, fileId));

    public static Stream CreateEncryptingStream(Stream inner, string token, Guid fileId) =>
        new AesCtrStream(inner, Derive(token, fileId));

    private static (byte[] Key, byte[] Iv) Derive(string token, Guid fileId)
    {
        var id = fileId.ToString("D").ToLowerInvariant();
        var prefix = BuildInviteKey.DerivationPrefix;
        var key = SHA256.HashData(Encoding.UTF8.GetBytes($"{prefix}|{token}|{id}|key"));
        var ivFull = SHA256.HashData(Encoding.UTF8.GetBytes($"{prefix}|{token}|{id}|iv"));
        return (key, ivFull.AsSpan(0, 16).ToArray());
    }

    private sealed class AesCtrStream : Stream
    {
        private const int BatchBytes = 64 * 1024;
        private readonly Stream inner;
        private readonly Aes aes;
        private readonly byte[] counter;
        private readonly byte[] keystream = new byte[16];
        private readonly byte[] counterBatch = new byte[BatchBytes];
        private readonly byte[] keyBatch = new byte[BatchBytes];
        private int keystreamPosition = 16;
        private bool disposed;

        public AesCtrStream(Stream inner, (byte[] Key, byte[] Iv) material)
        {
            this.inner = inner;
            counter = (byte[])material.Iv.Clone();
            aes = Aes.Create();
            aes.KeySize = 256;
            aes.Mode = CipherMode.ECB;
            aes.Padding = PaddingMode.None;
            aes.Key = material.Key;
        }

        public override bool CanRead => true;
        public override bool CanSeek => false;
        public override bool CanWrite => false;
        public override long Length => throw new NotSupportedException();
        public override long Position
        {
            get => throw new NotSupportedException();
            set => throw new NotSupportedException();
        }

        public override int Read(byte[] buffer, int offset, int count)
        {
            var read = inner.Read(buffer, offset, count);
            Transform(buffer.AsSpan(offset, read));
            return read;
        }

        public override async ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default)
        {
            var read = await inner.ReadAsync(buffer, cancellationToken).ConfigureAwait(false);
            Transform(buffer.Span[..read]);
            return read;
        }

        private void Transform(Span<byte> data)
        {
            var offset = 0;
            if (keystreamPosition < 16)
            {
                var take = Math.Min(16 - keystreamPosition, data.Length);
                for (var i = 0; i < take; i++) data[i] ^= keystream[keystreamPosition + i];
                keystreamPosition += take;
                offset = take;
            }

            var blocks = (data.Length - offset) / 16;
            while (blocks > 0)
            {
                var batchBlocks = Math.Min(blocks, BatchBytes / 16);
                var batchLength = batchBlocks * 16;
                var counters = counterBatch.AsSpan(0, batchLength);
                for (var b = 0; b < batchBlocks; b++)
                {
                    counter.CopyTo(counters.Slice(b * 16, 16));
                    IncrementCounter();
                }
                aes.EncryptEcb(counters, keyBatch.AsSpan(0, batchLength), PaddingMode.None);
                XorInPlace(data.Slice(offset, batchLength), keyBatch.AsSpan(0, batchLength));
                offset += batchLength;
                blocks -= batchBlocks;
            }

            var remaining = data.Length - offset;
            if (remaining > 0)
            {
                aes.EncryptEcb(counter, keystream, PaddingMode.None);
                IncrementCounter();
                for (var i = 0; i < remaining; i++) data[offset + i] ^= keystream[i];
                keystreamPosition = remaining;
            }
        }

        private static void XorInPlace(Span<byte> target, ReadOnlySpan<byte> key)
        {
            var i = 0;
            if (Vector.IsHardwareAccelerated)
            {
                var vectorSize = Vector<byte>.Count;
                var vectorBytes = target.Length - (target.Length % vectorSize);
                var targetVectors = MemoryMarshal.Cast<byte, Vector<byte>>(target[..vectorBytes]);
                var keyVectors = MemoryMarshal.Cast<byte, Vector<byte>>(key[..vectorBytes]);
                for (var v = 0; v < targetVectors.Length; v++) targetVectors[v] ^= keyVectors[v];
                i = vectorBytes;
            }
            for (; i < target.Length; i++) target[i] ^= key[i];
        }

        private void IncrementCounter()
        {
            for (var i = counter.Length - 1; i >= 0; i--)
            {
                counter[i] = unchecked((byte)(counter[i] + 1));
                if (counter[i] != 0) break;
            }
        }

        public override void Flush() { }
        public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
        public override void SetLength(long value) => throw new NotSupportedException();
        public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();

        protected override void Dispose(bool disposing)
        {
            if (disposed) return;
            disposed = true;
            if (disposing)
            {
                aes.Dispose();
                inner.Dispose();
            }
            base.Dispose(disposing);
        }
    }
}
