package solutions.semweb.nook.chat

/** Kind of a file, from its name */
object MimeTypes {

    fun mimeTypeOf(fileName: String): String {
        val extension = fileName.substringAfterLast('.', "").lowercase()
        return when (extension) {
            // Images
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "bmp" -> "image/bmp"
            "svg" -> "image/svg+xml"
            "tiff", "tif" -> "image/tiff"
            "ico" -> "image/x-icon"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "avif" -> "image/avif"

            // Documents
            "pdf" -> "application/pdf"
            "doc" -> "application/msword"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "docm" -> "application/vnd.ms-word.document.macroEnabled.12"
            "xls" -> "application/vnd.ms-excel"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "xlsm" -> "application/vnd.ms-excel.sheet.macroEnabled.12"
            "csv" -> "text/csv"
            "ppt" -> "application/vnd.ms-powerpoint"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            "pptm" -> "application/vnd.ms-powerpoint.presentation.macroEnabled.12"
            "odt" -> "application/vnd.oasis.opendocument.text"
            "ods" -> "application/vnd.oasis.opendocument.spreadsheet"
            "odp" -> "application/vnd.oasis.opendocument.presentation"
            "odg" -> "application/vnd.oasis.opendocument.graphics"
            "rtf" -> "application/rtf"
            "tex" -> "application/x-tex"

            // Text
            "txt" -> "text/plain"
            "html", "htm" -> "text/html"
            "css" -> "text/css"
            "js" -> "text/javascript"
            "json" -> "application/json"
            "xml" -> "application/xml"
            "md" -> "text/markdown"
            "log" -> "text/plain"
            "yml", "yaml" -> "text/yaml"
            "ini", "cfg" -> "text/plain"

            // Audio
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "ogg" -> "audio/ogg"
            "flac" -> "audio/flac"
            "aac" -> "audio/aac"
            "m4a" -> "audio/mp4"
            "wma" -> "audio/x-ms-wma"
            "mid", "midi" -> "audio/midi"
            "opus" -> "audio/opus"
            "amr" -> "audio/amr"

            // Video
            "mp4" -> "video/mp4"
            "avi" -> "video/x-msvideo"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "wmv" -> "video/x-ms-wmv"
            "flv" -> "video/x-flv"
            "3gp" -> "video/3gpp"
            "3gpp" -> "video/3gpp"
            "m4v" -> "video/mp4"
            "mpg", "mpeg" -> "video/mpeg"

            // Archives
            "zip" -> "application/zip"
            "rar" -> "application/x-rar-compressed"
            "7z" -> "application/x-7z-compressed"
            "tar" -> "application/x-tar"
            "gz" -> "application/gzip"
            "bz2" -> "application/x-bzip2"
            "xz" -> "application/x-xz"
            "tgz", "tar.gz" -> "application/gzip"

            // APK & Apps
            "apk" -> "application/vnd.android.package-archive"

            // Ebooks
            "epub" -> "application/epub+zip"
            "mobi" -> "application/x-mobipocket-ebook"
            "azw", "azw3" -> "application/vnd.amazon.ebook"
            "fb2" -> "application/x-fictionbook+xml"

            // Fonts
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"

            // Vector Graphics
            "ai" -> "application/postscript"
            "eps" -> "application/postscript"
            "psd" -> "image/vnd.adobe.photoshop"

            // Database
            "sqlite", "sqlite3", "db" -> "application/x-sqlite3"
            "sql" -> "application/sql"

            // Certificate & Keys
            "pem" -> "application/x-pem-file"
            "crt" -> "application/x-x509-ca-cert"
            "key" -> "application/pgp-keys"

            // Calendar & Contacts
            "ics" -> "text/calendar"
            "vcf" -> "text/vcard"
            "vcard" -> "text/vcard"

            // Others
            "torrent" -> "application/x-bittorrent"
            "iso" -> "application/x-iso9660-image"
            "dmg" -> "application/x-apple-diskimage"
            "exe" -> "application/vnd.microsoft.portable-executable"
            "msi" -> "application/x-msi"
            "bin" -> "application/octet-stream"
            "dat" -> "application/octet-stream"

            else -> "application/octet-stream"
        }
    }

    /** True for files that can be shown as plain text in the built-in viewer. */
    fun isTextLike(fileName: String): Boolean {
        val type = mimeTypeOf(fileName)
        return type.startsWith("text/") ||
            type == "application/json" || type == "application/xml" || type == "application/sql"
    }
}
