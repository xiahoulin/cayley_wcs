package com.cayleywcs.adapter.rm;

import com.cayleywcs.adapter.*;
import org.springframework.stereotype.Component;

@Component
public class RobotManagerAdapterProvider implements ApplicationAdapterProvider {
    public String adapterType(){return "robot_manager";}
    public ProtocolAdapter create(AdapterContext ctx){return new RobotManagerAdapter();}
}
