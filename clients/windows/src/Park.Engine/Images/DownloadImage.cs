using System.Buffers.Binary;
using System.Globalization;

namespace Park.Engine.Images;

public static class DownloadImage
{
    public static string? Extension(ReadOnlySpan<byte> b)
    {
        if (b.Length < 12) return null;
        if (b.StartsWith(new byte[] { 137, 80, 78, 71, 13, 10, 26, 10 })) return ".png";
        if (b.StartsWith(new byte[] { 255, 216, 255 })) return ".jpg";
        if (b.StartsWith("GIF87a"u8) || b.StartsWith("GIF89a"u8)) return ".gif";
        if (b.StartsWith("RIFF"u8) && b[8..].StartsWith("WEBP"u8)) return ".webp";
        if (b.StartsWith("BM"u8)) return ".bmp";
        if (!b[4..].StartsWith("ftyp"u8)) return null;
        var brand = b[8..12];
        if (brand.SequenceEqual("avif"u8) || brand.SequenceEqual("avis"u8)) return ".avif";
        if (brand.SequenceEqual("heic"u8) || brand.SequenceEqual("heix"u8) ||
            brand.SequenceEqual("hevc"u8) || brand.SequenceEqual("hevx"u8)) return ".heic";
        if (!brand.SequenceEqual("mif1"u8) && !brand.SequenceEqual("msf1"u8)) return null;
        var size = BinaryPrimitives.ReadUInt32BigEndian(b);
        for (int i = 16; i + 4 <= size && i + 4 <= b.Length && i < 64; i += 4)
            if (b[i..].StartsWith("avif"u8) || b[i..].StartsWith("avis"u8)) return ".avif";
        return ".heif";
    }

    private static bool Supported(string extension) =>
        extension is ".jpg" or ".png" or ".webp" or ".gif" or ".bmp" or ".avif" or ".heic" or ".heif" or ".img";

    // A chapter manifest may come from an older installation or an imported folder.
    public static string PagePath(string directory, int index, string extension)
    {
        if (index < 0 || !Supported(extension)) throw new InvalidDataException();
        return Path.Combine(directory, index.ToString("D4", CultureInfo.InvariantCulture) + extension);
    }

    private static bool CanResume(FileInfo file)
    {
        // 只读取签名，避免续传时将整章图片载入内存。旧 .img 允许未知编码。
        if (file.Length < 12) return false;
        Span<byte> header = stackalloc byte[64];
        try
        {
            using var stream = file.OpenRead();
            var bytes = header[..stream.ReadAtLeast(header, header.Length, throwOnEndOfStream: false)];
            return bytes.Length >= 12 && (file.Extension == ".img" || Extension(bytes) == file.Extension);
        }
        catch (FileNotFoundException) { return false; }
    }

    public static string?[] Resume(string directory, int count, CancellationToken ct)
    {
        var extensions = new string?[count];
        foreach (var file in new DirectoryInfo(directory).EnumerateFiles())
        {
            ct.ThrowIfCancellationRequested();
            var stem = Path.GetFileNameWithoutExtension(file.Name);
            if (!int.TryParse(stem, NumberStyles.None, CultureInfo.InvariantCulture, out var index)
                || index >= count || stem != index.ToString("D4", CultureInfo.InvariantCulture)
                || !Supported(file.Extension) || file.Attributes.HasFlag(FileAttributes.ReparsePoint)
                || !CanResume(file)) continue;
            // Prefer a freshly downloaded page over a legacy .img without modifying old files.
            if (extensions[index] == null || extensions[index] == ".img") extensions[index] = file.Extension;
            else if (file.Extension != ".img") extensions[index] = "";
        }
        // If multiple formats coexist after an interrupted replacement, fetch that page again.
        for (var i = 0; i < count; i++)
            if (extensions[i] == "") extensions[i] = null;
        return extensions;
    }
}
