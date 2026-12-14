import { updateSetting } from '@/core/common'
import { useI18n } from '@/lang'
import { createStyle } from '@/utils/tools'
import { memo } from 'react'
import { View } from 'react-native'
import { useSettingValue } from '@/store/setting/hook'


import CheckBoxItem from '../../components/CheckBoxItem'

export default memo(() => {
  const t = useI18n()
  const enable = useSettingValue('player.audioVisualization')
  const setEnable = (enable: boolean) => {
    updateSetting({ 'player.audioVisualization': enable })
  }

  return (
    <View style={styles.content}>
      <CheckBoxItem
        check={enable}
        onChange={setEnable}
        helpDesc={t('setting_play_audio_visualization_tip')}
        label={t('setting_play_audio_visualization')}
      />
    </View>
  )
})


const styles = createStyle({
  content: {
    marginTop: 5,
  },
})
