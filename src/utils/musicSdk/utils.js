import { stringMd5 } from 'react-native-quick-md5'
import { decodeName } from '../index'

/**
 * 获取音乐音质
 * @param {*} info
 * @param {*} type
 */

export const QUALITYS = ['master', 'atmos', 'flac24bit', 'flac', 'wav', 'ape', '320k', '192k', '128k']
export const getMusicType = (info, type) => {
  // 兼容旧设置中已取消的 atmosplus
  if (type == 'atmosplus') type = 'atmos'
  let startIndex = QUALITYS.indexOf(type)
  if (startIndex < 0) startIndex = 0

  const list = global.lx.qualityList[info.source]
  const types = info._types || {}
  // 先按曲目实际拥有的 _types 从所选档向下找；不同音源返回的档位可能不一致，
  // 不能因为音源声明里没有 master/atmos 就直接掉到 128k。
  for (const quality of QUALITYS.slice(startIndex)) {
    if (types[quality] && (!list || list.includes(quality))) return quality
  }
  for (const quality of QUALITYS.slice(startIndex)) {
    if (types[quality]) return quality
  }
  return '128k'
}

export const toMD5 = str => stringMd5(str)


/**
 * 格式化歌手
 * @param singers 歌手数组
 * @param nameKey 歌手名键值
 * @param join 歌手分割字符
 */
export const formatSingerName = (singers, nameKey = 'name', join = '、') => {
  if (Array.isArray(singers)) {
    const singer = []
    singers.forEach(item => {
      let name = item[nameKey]
      if (!name) return
      singer.push(name)
    })
    return decodeName(singer.join(join))
  }
  return decodeName(String(singers ?? ''))
}
