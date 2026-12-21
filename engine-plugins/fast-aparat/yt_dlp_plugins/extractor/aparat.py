from urllib.parse import urlsplit

from yt_dlp.extractor.aparat import AparatIE
from yt_dlp.utils import ExtractorError, int_or_none, strip_or_none, traverse_obj, url_or_none


class FastAparatIE(AparatIE, plugin_name='fast'):
    @staticmethod
    def _media_url(value):
        value = url_or_none(value)
        if not value:
            return None
        try:
            parsed = urlsplit(value)
        except ValueError:
            return None
        host = parsed.hostname or ''
        if parsed.scheme in ('http', 'https') and not parsed.username and (
                host == 'aparat.com' or host.endswith('.aparat.com')):
            return value

    def _real_extract(self, url):
        video_id = self._match_id(url)
        page_url = f'https://www.aparat.com/v/{video_id}'
        response = self._download_json(
            f'https://www.aparat.com/api/fa/v1/video/video/show/videohash/{video_id}',
            video_id, 'Downloading Aparat video metadata', fatal=False)
        video = traverse_obj(response, ('data', 'attributes', {dict}))
        if not video:
            return super()._real_extract(url)

        if video.get('deleted') == 'yes':
            raise ExtractorError('Aparat has removed this video.', expected=True)
        if video.get('video_pass') not in (None, '', False, '0', 'no'):
            raise ExtractorError('This Aparat video requires a password.', expected=True)
        if video.get('can_download') is False:
            raise ExtractorError('Aparat has disabled downloads for this video.', expected=True)

        formats = []
        for source in traverse_obj(video, ('file_link_all', ..., {dict})):
            profile = str(source.get('profile') or '')
            height = int_or_none(profile.lower().removesuffix('p'))
            for media_url in traverse_obj(source, ('urls', ..., {self._media_url})):
                formats.append({
                    'url': media_url,
                    'ext': 'mp4',
                    'format_id': f'http-{profile}' if profile else 'http',
                    'height': height,
                })

        if not formats:
            hls = self._media_url(video.get('hls_link')) or traverse_obj(
                video, ('hls', 'link', {self._media_url}))
            if hls:
                formats = self._extract_m3u8_formats(
                    hls, video_id, 'mp4', entry_protocol='m3u8_native',
                    m3u8_id='hls', fatal=False, headers={'Referer': page_url})
        if not formats:
            return super()._real_extract(url)

        return {
            'id': video_id,
            'title': strip_or_none(video.get('title')) or f'Aparat video {video_id}',
            'description': strip_or_none(video.get('description')),
            'thumbnail': self._media_url(video.get('big_poster')),
            'duration': int_or_none(video.get('duration')),
            'age_limit': 0 if video.get('kids_friendly') == 'yes' else None,
            'formats': formats,
            'http_headers': {'Referer': page_url},
        }
