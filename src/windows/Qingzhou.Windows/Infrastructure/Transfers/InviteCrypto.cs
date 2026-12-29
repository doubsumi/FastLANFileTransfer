using System.IO;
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
        private readonly Stream inner;
        private readonly Aes aes;
        private readonly byte[] counter;
        private readonly byte[] keystream = new byte[16];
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
            for (var i = 0; i < data.Length; i++)
            {
                if (keystreamPosition == 16)
                {
                    aes.EncryptEcb(counter, keystream, PaddingMode.None);
                    IncrementCounter();
                    keystreamPosition = 0;
                }
                data[i] ^= keystream[keystreamPosition++];
            }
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
