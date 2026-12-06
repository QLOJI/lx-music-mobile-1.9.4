// 音质小标（列表行右侧/源徽标内）的统一命名。
// 全仓只有两处列表行在渲染音质小标：
//   src/components/OnlineList/ListItem.tsx（搜索/排行榜/歌单共用行）
//   src/screens/Home/Views/Mylist/MusicList/ListItem.tsx（我的列表）
// 都走本文件的 getQualityTagInfo，保证文案永远一致。

// 音质展示顺序与设置页保持一致：Master、Atmos、24bit、SQ、HQ、128K。
// atmosplus 是旧版遗留标记，统一按 Atmos 显示。
export const QUALITY_TAG_ORDER: LX.Quality[] = ['master', 'atmos', 'flac24bit', 'flac', '320k', '128k']

type Qualitys = LX.Music._MusicQualityType | LX.Music._MusicQualityTypeKg | undefined

const getQualityTag = (qualitys: Qualitys, t: (key: string) => string): { text: string, premium: boolean } => {
  if (!qualitys) return { text: '', premium: false }
  if (qualitys.master) return { text: 'Master', premium: true }
  if (qualitys.atmosplus || qualitys.atmos) return { text: 'Atmos', premium: true }
  if (qualitys.flac24bit) return { text: t('quality_lossless_24bit'), premium: true }
  if (qualitys.flac || qualitys.ape || qualitys.wav) return { text: t('quality_lossless'), premium: true }
  if (qualitys['320k']) return { text: t('quality_high_quality'), premium: false }
  if (qualitys['192k']) return { text: '192K', premium: false }
  if (qualitys['128k']) return { text: '128K', premium: false }
  return { text: '', premium: false }
}

export const getQualityTagInfo = (musicInfo: { source: LX.Source, meta: { _qualitys?: LX.Music._MusicQualityType | LX.Music._MusicQualityTypeKg } }, t: (key: string) => string): { text: string, premium: boolean } => {
  if (musicInfo.source == 'local') return { text: '', premium: false }
  return getQualityTag(musicInfo.meta?._qualitys, t)
}
