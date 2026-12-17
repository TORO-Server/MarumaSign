package marumasa.marumasa_sign.core.media;

import marumasa.marumasa_sign.core.net.Http;

import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;
import org.xml.sax.XMLReader;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.FactoryConfigurationError;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParser;
import javax.xml.parsers.SAXParserFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 再生リスト (HLS の m3u8、DASH の mpd) に書かれた URL を、FFmpeg に渡す前に確かめる。
 *
 * FFmpeg に許す通信の種類 (MediaPlayer.PROTOCOLS) は http,https,tcp,tls,crypto のままにしている。tcp を
 * 許可リストから外すと、FFmpeg の http・https の実装が、ソケットを開くのに内部でこの tcp モジュールを使っており、
 * その内部の open も同じ許可リストで確かめられるため、http・https の再生そのものができなくなることを確かめた
 * (:core:securityCheck の「FFmpeg plays http through the proxy」などが失敗する。直接 ffmpeg で https を開いても
 * 「Protocol 'tcp' not on whitelist」で失敗する)。そのため許可リストは変えず、代わりに再生リストの中身を
 * FFmpeg に渡す前にここで確かめる。
 *
 * 再生リストの中の、区切られたファイル・鍵・初期化区間・入れ子の再生リストなどの URL のうち、スキームを明示した
 * ものは http か https でなければならない (tcp://、udp://、crypto+tcp:// など、FilteringProxy を通らない
 * 通信を直接 FFmpeg にさせることになるため)。
 * スキームのない参照 (相対参照) は、再生リスト自身が持つ http・https のスキームを引き継ぐだけなので問題ない。
 * 「//host/path」のようにスキームを省いてホストだけ変える参照 (scheme-relative) も拒まない。これは FFmpeg の
 * http ハンドラーが、解決した行き先を (再生リストの URL と同じく) FilteringProxy に通してもう一度確かめるため。
 *
 * 再生リスト自身のダウンロードも、看板の通信と同じ安全な経路 (Http.download。UrlPolicy と FilteringProxy を使い、
 * リダイレクトのたびに行き先を確かめる) で行うので、再生リストの取得そのものを手元や家の中のネットワークに
 * 向けさせることもできない。
 *
 * HLS のマスター再生リストが参照するバリアント・音声・字幕の再生リストは、その中のセグメントの URL も確かめる
 * 必要があるので、限った深さと回数まで再帰的に取得して確かめる。DASH は、入れ子の mpd を参照することは通常なく
 * (稀な xlink:href による要素の差し替えは対象外とする)、代わりに BaseURL・SegmentTemplate・SegmentList・
 * SegmentURL・Initialization など、URL を持つ要素と属性をすべて (入れ子をたどらずに) 確かめる。
 *
 * 再生リストらしい中身 (Ffmpeg.isPlaylist) なのに、ここで読み取れる形式 (HLS・DASH) と分からなければ、
 * 確かめないまま FFmpeg に渡すとこの確認の意味がなくなるので、再生を拒む (確実でなければ拒む)。
 */
final class PlaylistGuard {

    // 入れ子の再生リストをたどる深さと、たどる回数の上限 (たくさんの入れ子や参照で待たされ続けないように)
    private static final int MAX_DEPTH = 4;
    private static final int MAX_FETCHES = 24;
    // ここでの確認全体にかける時間の上限。遅いサーバーを使って、再生そのものを長く止まらせないため
    private static final long BUDGET_NANOS = 20L * 1000000000L;
    // DASH の要素数の上限。考え方は SvgDocument.MAX_ELEMENTS と同じ
    private static final int MAX_DASH_ELEMENTS = 100000;

    private static final Pattern SCHEME = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*:");
    private static final Pattern URI_ATTRIBUTE = Pattern.compile("URI=\"([^\"]*)\"");

    private PlaylistGuard() {
    }

    /**
     * url が再生リストなら、中身を取ってきて確かめる。再生リストでなければ (ふつうの動画や音声なら)
     * 何もしない。見つかった問題は IOException にする。
     */
    static void check(String url) throws IOException {
        validate(url, 0, new int[1], System.nanoTime() + BUDGET_NANOS);
    }

    private static void validate(String url, int depth, int[] fetches, long deadline) throws IOException {
        if (depth > MAX_DEPTH) throw new IOException("Playlist is nested too deep: " + url);
        if (++fetches[0] > MAX_FETCHES) throw new IOException("A playlist refers to too many other playlists: " + url);
        // 先頭だけを見て再生リストかどうかを決める。再生リストでなければ、これまでどおり中身を取らずに FFmpeg に任せる
        final byte[] data = Http.downloadBefore(url, new Http.ContentCheck() {
            @Override
            public int maxBytes(byte[] head, int length, String name) {
                return Ffmpeg.isPlaylist(head) ? Http.MAX_SIZE : 0;
            }
        }, deadline);
        if (data == null) return;
        String text = new String(data, StandardCharsets.UTF_8);
        if (text.startsWith("﻿")) text = text.substring(1);
        final String lower = text.toLowerCase(Locale.ROOT);
        if (lower.contains("#extm3u")) {
            validateHls(text, url, depth, fetches, deadline);
        } else if (lower.contains("<mpd")) {
            validateDash(data, url);
        } else {
            // ffconcat (ローカルのファイルをつなげる形式) や IMF の CompositionPlaylist など、ここで読み取る
            // 仕組みを持たない形式。確かめられないまま FFmpeg に渡すと、この確認が素通りになるので拒む
            throw new IOException("Cannot validate this playlist format: " + url);
        }
    }

    // ---------- HLS (m3u8) ----------

    private static void validateHls(String text, String baseUrl, int depth, int[] fetches, long deadline) throws IOException {
        boolean expectVariant = false;
        for (String raw : text.split("\r\n|\r|\n")) {
            final String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.charAt(0) == '#') {
                final String inlineUri = uriAttribute(line);
                if (inlineUri != null) {
                    checkScheme(inlineUri, baseUrl);
                    // #EXT-X-MEDIA (ほかの音声・字幕) と #EXT-X-I-FRAME-STREAM-INF の URI は、それ自体が再生リスト
                    if (line.startsWith("#EXT-X-MEDIA") || line.startsWith("#EXT-X-I-FRAME-STREAM-INF")) {
                        validate(resolve(baseUrl, inlineUri), depth + 1, fetches, deadline);
                    }
                }
                if (line.startsWith("#EXT-X-STREAM-INF")) expectVariant = true;
                continue;
            }
            // コメントでない行は URL (分割されたファイル。#EXT-X-STREAM-INF の次ならバリアントの再生リスト)
            checkScheme(line, baseUrl);
            if (expectVariant) {
                validate(resolve(baseUrl, line), depth + 1, fetches, deadline);
                expectVariant = false;
            }
        }
    }

    private static String uriAttribute(String line) {
        final Matcher matcher = URI_ATTRIBUTE.matcher(line);
        return matcher.find() ? matcher.group(1) : null;
    }

    // ---------- DASH (mpd) ----------

    // DASH は、BaseURL・SegmentTemplate・SegmentList・SegmentURL・Initialization の URL を持つ要素・属性を
    // すべて確かめる。入れ子の mpd (xlink:href による差し替えなど) をたどることはしない (稀なため、対象外とする)
    private static void validateDash(byte[] data, String baseUrl) throws IOException {
        final List<String> uris = new ArrayList<String>();
        try {
            final XMLReader reader = newSecureReader();
            final DashHandler handler = new DashHandler(uris);
            reader.setContentHandler(handler);
            reader.setEntityResolver(handler);
            reader.setErrorHandler(handler);
            reader.parse(new InputSource(new ByteArrayInputStream(data)));
        } catch (SAXException e) {
            throw new IOException("Could not parse the DASH manifest: " + e.getMessage(), e);
        } catch (ParserConfigurationException e) {
            throw new IOException("Could not parse the DASH manifest: " + e.getMessage(), e);
        }
        for (String uri : uris) checkScheme(uri, baseUrl);
    }

    // 外部の DTD や実体を読まない設定の XML パーサー (SvgDocument.newReader と同じ考え方)
    private static XMLReader newSecureReader() throws ParserConfigurationException, SAXException {
        SAXParserFactory factory;
        try {
            // ほかの MOD が入れた XML パーサーではなく、設定の効き方が分かっている JDK のものを使う
            factory = SAXParserFactory.newInstance("com.sun.org.apache.xerces.internal.jaxp.SAXParserFactoryImpl", null);
        } catch (FactoryConfigurationError | RuntimeException e) {
            factory = SAXParserFactory.newInstance();
        }
        factory.setNamespaceAware(true);
        factory.setValidating(false);
        factory.setXIncludeAware(false);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        setFeature(factory, "http://xml.org/sax/features/external-general-entities", false);
        setFeature(factory, "http://xml.org/sax/features/external-parameter-entities", false);
        setFeature(factory, "http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        final SAXParser parser = factory.newSAXParser();
        setProperty(parser, XMLConstants.ACCESS_EXTERNAL_DTD, "");
        setProperty(parser, XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        // 読み手そのものにも、外部の実体を読まない設定をする (工場の設定が読み手に伝わらない XML パーサーのため)
        final XMLReader reader = parser.getXMLReader();
        reader.setFeature("http://xml.org/sax/features/external-general-entities", false);
        reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        try {
            reader.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        } catch (SAXException e) {
            // この設定を知らない XML パーサー。外部の DTD は resolveEntity が空の中身を返すので読まれない
        }
        return reader;
    }

    private static void setFeature(SAXParserFactory factory, String name, boolean value) {
        try {
            factory.setFeature(name, value);
        } catch (ParserConfigurationException | SAXException e) {
            // その設定を知らない XML パーサーでは、外部を読む機能もないので、そのまま進める
        }
    }

    private static void setProperty(SAXParser parser, String name, String value) {
        try {
            parser.setProperty(name, value);
        } catch (SAXException | RuntimeException e) {
            // その設定を知らない XML パーサー
        }
    }

    // BaseURL の中身と、media・initialization・sourceURL・index 属性を集める
    private static final class DashHandler extends DefaultHandler {
        private final List<String> uris;
        private StringBuilder baseUrlText;
        private int elements;

        DashHandler(List<String> uris) {
            this.uris = uris;
        }

        @Override
        public void startElement(String uri, String localName, String qName, Attributes attributes) throws SAXException {
            if (++elements > MAX_DASH_ELEMENTS) throw new SAXException("The DASH manifest has too many elements");
            final String name = localName == null || localName.isEmpty() ? qName : localName;
            if ("BaseURL".equalsIgnoreCase(name)) baseUrlText = new StringBuilder();
            addAttribute(attributes, "media");
            addAttribute(attributes, "initialization");
            addAttribute(attributes, "sourceURL");
            addAttribute(attributes, "index");
        }

        private void addAttribute(Attributes attributes, String name) {
            final String value = attributes.getValue(name);
            if (value != null && !value.isEmpty()) uris.add(value);
        }

        @Override
        public void characters(char[] ch, int start, int length) {
            if (baseUrlText != null) baseUrlText.append(ch, start, length);
        }

        @Override
        public void endElement(String uri, String localName, String qName) {
            final String name = localName == null || localName.isEmpty() ? qName : localName;
            if ("BaseURL".equalsIgnoreCase(name) && baseUrlText != null) {
                final String value = baseUrlText.toString().trim();
                if (!value.isEmpty()) uris.add(value);
                baseUrlText = null;
            }
        }

        // 外部の実体や DTD は、読まずに空として扱う
        @Override
        public InputSource resolveEntity(String publicId, String systemId) {
            return new InputSource(new StringReader(""));
        }

        @Override
        public void warning(SAXParseException e) {
        }

        @Override
        public void error(SAXParseException e) {
        }

        @Override
        public void fatalError(SAXParseException e) throws SAXException {
            throw e;
        }
    }

    // ---------- 共通 ----------

    // スキームを明示した参照は http か https でなければならない。相対参照 (スキームなし) や
    // scheme-relative (「//host/...」) は、再生リスト自身や FilteringProxy の確認に任せてよい
    private static void checkScheme(String reference, String baseUrl) throws IOException {
        if (reference == null) return;
        final String trimmed = reference.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("//")) return;
        final Matcher matcher = SCHEME.matcher(trimmed);
        if (!matcher.find()) return;
        final String scheme = trimmed.substring(0, matcher.end() - 1).toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IOException("Playlist references a disallowed URI scheme '" + scheme + "': " + baseUrl);
        }
    }

    private static String resolve(String base, String reference) throws IOException {
        try {
            return new URL(new URL(base), reference).toString();
        } catch (Exception e) {
            throw new IOException("Invalid playlist reference: " + reference, e);
        }
    }
}
