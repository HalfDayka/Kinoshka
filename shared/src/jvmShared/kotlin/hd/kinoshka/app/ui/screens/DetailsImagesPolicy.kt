package hd.kinoshka.app.ui.screens

/**
 * Блок «Кадры» нужен только пока идёт загрузка или когда есть что показать.
 * Пустой завершённый блок (ни кадров, ни трейлера) не рисуем.
 */
fun shouldShowImagesCard(
    imageCount: Int,
    hasTrailer: Boolean,
    imagesLoaded: Boolean
): Boolean = imageCount > 0 || hasTrailer || !imagesLoaded
