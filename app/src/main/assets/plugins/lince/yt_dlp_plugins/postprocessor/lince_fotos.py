"""
Arma un MP4 con las fotos de una publicación y su audio: cada foto dura lo mismo y entre todas cubren la canción.
Las fotos salen de `_lince_fotos` (TikTok de fotos, del extractor `lince_tiktok`) o, si lo bajado no trae imagen
—una foto fija con música: el sitio solo entrega el audio—, de la miniatura. Sin eso el resultado era un archivo de
solo audio, que WhatsApp rechaza como estado («este formato no está permitido»).
Se activa con `--use-postprocessor LinceFotos:when=after_move`; si no hay nada que armar, no hace nada.
Con `;foto=N` usa solo la foto N (desde 0) como imagen fija durante toda la canción.
"""
import os
import re
import shutil
import subprocess

from yt_dlp.networking import Request
from yt_dlp.postprocessor.ffmpeg import FFmpegPostProcessor
from yt_dlp.utils import Popen


def extension(cabecera):
    """La extensión real de una imagen por sus primeros bytes: ffmpeg elige el decodificador por el nombre."""
    if cabecera[:4] == b'RIFF' and cabecera[8:12] == b'WEBP':
        return 'webp'
    if cabecera[:8] == b'\x89PNG\r\n\x1a\n':
        return 'png'
    return 'jpg'


def medidas(salida_ffmpeg):
    """(ancho, alto) de la imagen, leídos de la salida de `ffmpeg -i`; (None, None) si no se ven."""
    m = re.search(r'Stream #0:\d+.*?: Video: [^\n]*?, (\d{2,5})x(\d{2,5})', salida_ffmpeg)
    return (int(m.group(1)), int(m.group(2))) if m else (None, None)


def elegir(fotos, foto):
    """Solo la foto pedida (`foto` llega como texto desde la línea de comandos); si no vale, todas."""
    if foto is not None and str(foto).isdigit() and int(foto) < len(fotos or []):
        return [fotos[int(foto)]]
    return fotos


class LinceFotosPP(FFmpegPostProcessor):
    def __init__(self, downloader=None, foto=None):
        super().__init__(downloader)
        self.foto = foto

    def run(self, info):
        fotos = elegir(info.get('_lince_fotos'), self.foto)
        audio = info.get('filepath')
        if not fotos and info.get('vcodec') == 'none' and info.get('thumbnail'):
            fotos = [{'url': info['thumbnail']}]
        if not fotos or not audio:
            return [], info

        base = os.path.splitext(audio)[0]
        rutas = []
        for i, f in enumerate(fotos):
            self.to_screen(f'Bajando la foto {i + 1} de {len(fotos)}')
            with self._downloader.urlopen(Request(f['url'], headers=info.get('http_headers') or {})) as r:
                datos = r.read()
            ruta = f'{base}.foto{i}.{extension(datos[:12])}'
            with open(ruta, 'wb') as out:
                out.write(datos)
            rutas.append(ruta)

        # El lienzo es el de la primera foto, con el alto tope en 1920 para no eternizar el encode en el teléfono.
        ancho, alto = fotos[0].get('ancho'), fotos[0].get('alto')
        if not ancho or not alto:
            # `ffmpeg -i` en vez de ffprobe: en el teléfono no siempre hay ffprobe.
            _, err, _ = Popen.run([self.executable, '-hide_banner', '-i', rutas[0]], text=True,
                                  stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
            ancho, alto = medidas(err or '')
        ancho, alto = ancho or 1080, alto or 1920
        if alto > 1920:
            ancho, alto = ancho * 1920 // alto, 1920
        ancho, alto = ancho // 2 * 2, alto // 2 * 2

        total = self._get_real_video_duration(audio, fatal=False) or info.get('duration') or 3 * len(rutas)
        cada = total / len(rutas)
        # `out_range=tv`: un JPEG es de rango completo y saldría como yuvj420p, que LinceCompat recodifica entero.
        filtros = ''.join(
            f'[{i}:v]scale={ancho}:{alto}:force_original_aspect_ratio=decrease:out_range=tv,'
            f'pad={ancho}:{alto}:(ow-iw)/2:(oh-ih)/2,setsar=1,fps=15,format=yuv420p[v{i}];'
            for i in range(len(rutas)))
        filtros += ''.join(f'[v{i}]' for i in range(len(rutas))) + f'concat=n={len(rutas)}:v=1:a=0[v]'

        # El audio puede venir ya como .mp4 (así lo entrega TikTok): la salida no puede pisar su propia entrada.
        tmp, salida = base + '.lince-fotos.mp4', base + '.mp4'
        self.to_screen(f'Armando el video con {len(rutas)} foto(s): "{salida}"')
        self.real_run_ffmpeg(
            [(r, ['-loop', '1', '-t', f'{cada:.3f}']) for r in rutas] + [(audio, [])],
            [(tmp, [
                '-filter_complex', filtros, '-map', '[v]', '-map', f'{len(rutas)}:a',
                '-map_metadata', str(len(rutas)),
                '-c:v', 'libx264', '-preset', 'veryfast', '-tune', 'stillimage',
                '-c:a', 'aac', '-b:a', '192k', '-shortest', '-movflags', '+faststart'])])
        for f in [audio, *rutas]:
            os.remove(f)
        os.replace(tmp, salida)

        info['filepath'] = salida
        info['ext'] = 'mp4'
        return [], info


if __name__ == '__main__':  # autocomprobación: python lince_fotos.py
    assert extension(b'RIFF\x00\x00\x00\x00WEBPVP8 ') == 'webp'
    assert extension(b'\x89PNG\r\n\x1a\n\x00\x00\x00\r') == 'png'
    assert extension(b'\xff\xd8\xff\xe0\x00\x10JFIF\x00\x01') == 'jpg'
    assert medidas("Input #0, image2\n  Stream #0:0: Video: mjpeg (Baseline), yuvj420p(pc, bt470bg/unknown/unknown), 720x538 [SAR 1:1 DAR 360:269], 25 fps") == (720, 538)
    assert medidas('no es una imagen') == (None, None)
    assert elegir(['a', 'b', 'c'], '1') == ['b']
    assert elegir(['a', 'b'], None) == ['a', 'b']
    assert elegir(['a', 'b'], '7') == ['a', 'b']
    assert elegir(None, '0') is None
    print('ok')
